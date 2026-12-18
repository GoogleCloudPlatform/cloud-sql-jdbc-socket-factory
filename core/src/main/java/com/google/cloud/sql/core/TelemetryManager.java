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
import com.google.auth.oauth2.ComputeEngineCredentials;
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
import io.opentelemetry.sdk.metrics.ExemplarFilter;
import io.opentelemetry.sdk.metrics.InstrumentSelector;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.SdkMeterProviderBuilder;
import io.opentelemetry.sdk.metrics.View;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns built-in metrics lifecycle for one {@link Connector}: default-on/universe gating,
 * asynchronous shared {@link MetricServiceClient} initialization on a dedicated daemon executor,
 * per-project OTel {@link SdkMeterProvider}, per-instance immutable recorders (with bounded early
 * buffering), abandoned-socket {@link InstrumentedSocket.Tracker}, and bounded shutdown flush.
 */
final class TelemetryManager {
  private static final Logger logger = LoggerFactory.getLogger(TelemetryManager.class);
  private static final AtomicInteger TELEMETRY_THREAD_COUNTER = new AtomicInteger(1);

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
  private final ScheduledExecutorService telemetryExecutor;
  private final String userAgent;
  private final String connectorVersion;
  private final boolean enabled;
  private final String effectiveUniverseDomain;
  private final String applicationName;

  private final InstrumentedSocket.Tracker socketTracker = new InstrumentedSocket.Tracker();
  private final ConcurrentHashMap<String, ProjectProvider> providers = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, MetricRecorder> recorders = new ConcurrentHashMap<>();
  private final List<PendingRecorder> pendingRecorders = new ArrayList<>();

  private final Object stateLock = new Object();
  private final AtomicBoolean recorderErrorLogged = new AtomicBoolean(false);
  private final CompletableFuture<Void> initFuture;
  private volatile boolean initialized = false;
  private volatile boolean closed = false;
  private volatile MetricServiceClient monitoringClient;
  private volatile ScheduledFuture<?> reaperFuture;
  private volatile String clientUid = "";
  private volatile String clientRegion = TelemetryConstants.UNKNOWN_VALUE;
  private volatile String computePlatform = TelemetryConstants.UNKNOWN_VALUE;
  private volatile String principal = "";

  TelemetryManager(
      ConnectorConfig config,
      CredentialFactory credentialFactory,
      String userAgent,
      String connectorVersion) {
    this(config, credentialFactory, userAgent, connectorVersion, System::getenv);
  }

  TelemetryManager(
      ConnectorConfig config,
      CredentialFactory credentialFactory,
      String userAgent,
      String connectorVersion,
      Function<String, String> envGetter) {
    this.config = config;
    this.credentialFactory = credentialFactory;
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
            : ud.trim().toLowerCase(Locale.ROOT);

    boolean isDefaultUniverse =
        TelemetryConstants.DEFAULT_UNIVERSE_DOMAIN.equals(effectiveUniverseDomain);
    // Do not pre-trim before isDefaultUniverseEndpoint() so leading/trailing control chars (e.g.
    // NUL/CR/LF) are caught by the raw control-char guard.
    boolean customAdminEndpoint =
        config.getAdminRootUrl() != null
            && !TelemetryConstants.isDefaultUniverseEndpoint(config.getAdminRootUrl());
    boolean customSqlDataEndpoint =
        config.getSqlDataEndpoint() != null
            && !TelemetryConstants.isDefaultUniverseEndpoint(config.getSqlDataEndpoint());

    if (isDefaultUniverse && (customAdminEndpoint || customSqlDataEndpoint)) {
      logger.debug(
          "built-in metrics are disabled when a custom non-googleapis.com endpoint is paired with"
              + " the default universe domain");
      this.enabled = false;
    } else if (config.getEnableBuiltInMetrics() != null) {
      this.enabled = config.getEnableBuiltInMetrics();
    } else if (!isDefaultUniverse) {
      logger.debug(
          "built-in metrics are off by default in universe '{}'; set"
              + " cloudSqlEnableBuiltInMetrics=true to enable them",
          TelemetryConstants.sanitizeForLog(effectiveUniverseDomain));
      this.enabled = false;
    } else {
      this.enabled = true;
    }

    if (this.enabled) {
      this.telemetryExecutor = createTelemetryExecutor();
      this.initFuture = CompletableFuture.runAsync(this::runInitialization, this.telemetryExecutor);
    } else {
      this.telemetryExecutor = null;
      this.initialized = true;
      this.initFuture = CompletableFuture.completedFuture(null);
    }
  }

  private static ScheduledExecutorService createTelemetryExecutor() {
    return Executors.newScheduledThreadPool(
        2,
        r -> {
          Thread t =
              new Thread(r, "cloud-sql-telemetry-" + TELEMETRY_THREAD_COUNTER.getAndIncrement());
          t.setDaemon(true);
          return t;
        });
  }

  /**
   * Waits up to {@code timeoutMs} for async telemetry initialization (including {@link
   * PendingRecorder} replay) to finish, fail-open.
   */
  void awaitInitialization(long timeoutMs) {
    if (initFuture.isDone() || !enabled || closed) {
      return;
    }
    try {
      initFuture.get(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
    } catch (TimeoutException | ExecutionException | CancellationException ignored) {
      // Strictly fail-open: never stall or fail a connection dial on telemetry init.
    }
  }

  boolean isEnabled() {
    return enabled;
  }

  InstrumentedSocket.Tracker getSocketTracker() {
    return socketTracker;
  }

  private static boolean isKnownEngine(String databaseEngineType) {
    return databaseEngineType != null
        && !databaseEngineType.isEmpty()
        && !TelemetryConstants.UNKNOWN_VALUE.equals(databaseEngineType);
  }

  private static String normalizeEngine(String databaseEngineType) {
    return (databaseEngineType == null || databaseEngineType.isEmpty())
        ? TelemetryConstants.UNKNOWN_VALUE
        : databaseEngineType;
  }

  private static String instanceKey(CloudSqlInstanceName instanceName) {
    return instanceName.getProjectId()
        + ":"
        + instanceName.getRegionId()
        + ":"
        + instanceName.getInstanceId();
  }

  MetricRecorder getRecorder(CloudSqlInstanceName instanceName, String databaseEngineType) {
    return getRecorder(instanceName, databaseEngineType, true);
  }

  MetricRecorder getRecorder(
      CloudSqlInstanceName instanceName, String databaseEngineType, boolean allowBlockingInit) {
    if (!enabled || closed || instanceName == null) {
      return NullMetricRecorder.INSTANCE;
    }
    String key = instanceKey(instanceName);
    boolean hasKnownEngine = isKnownEngine(databaseEngineType);
    try {
      MetricRecorder existing = recorders.get(key);
      if (existing != null && !(existing instanceof PendingRecorder)) {
        if (hasKnownEngine
            && TelemetryConstants.UNKNOWN_VALUE.equals(existing.getDatabaseEngine())) {
          MetricRecorder upgraded =
              recorders.compute(
                  key,
                  (k, cur) -> {
                    if (cur == null) {
                      return null;
                    }
                    if (TelemetryConstants.UNKNOWN_VALUE.equals(cur.getDatabaseEngine())) {
                      return cur.withDatabaseEngine(databaseEngineType);
                    }
                    return cur;
                  });
          if (closed) {
            if (upgraded != null) {
              recorders.remove(key, upgraded);
            }
            return NullMetricRecorder.INSTANCE;
          }
          return upgraded == null ? NullMetricRecorder.INSTANCE : upgraded;
        }
        return existing;
      }

      if (!initialized) {
        if (allowBlockingInit) {
          awaitInitialization(TelemetryConstants.INIT_WAIT_TIMEOUT_MS);
        }
        if (!initialized) {
          MetricRecorder pending =
              getOrCreatePendingRecorder(key, instanceName, databaseEngineType);
          if (pending != null) {
            return pending;
          }
          // Initialization completed just before entering stateLock; fall through to real recorder.
        }
      }

      return getOrCreateRealRecorder(key, instanceName, databaseEngineType, hasKnownEngine);
    } catch (Throwable err) {
      if (err instanceof VirtualMachineError) {
        throw (VirtualMachineError) err;
      }
      if (recorderErrorLogged.compareAndSet(false, true)) {
        logger.debug(
            "Built-in metrics recorder failed to initialize: {}",
            TelemetryConstants.singleLine(err));
      }
      return NullMetricRecorder.INSTANCE;
    }
  }

  private MetricRecorder getOrCreatePendingRecorder(
      String key, CloudSqlInstanceName instanceName, String databaseEngineType) {
    boolean hasKnownEngine = isKnownEngine(databaseEngineType);
    synchronized (stateLock) {
      if (closed) {
        return NullMetricRecorder.INSTANCE;
      }
      if (initialized) {
        return null;
      }
      MetricRecorder cur = recorders.get(key);
      if (cur != null) {
        if (hasKnownEngine && TelemetryConstants.UNKNOWN_VALUE.equals(cur.getDatabaseEngine())) {
          if (cur instanceof PendingRecorder) {
            if (pendingRecorders.size() >= TelemetryConstants.MAX_PENDING_RECORDERS) {
              return cur;
            }
            PendingRecorder upgraded =
                new PendingRecorder(key, instanceName, normalizeEngine(databaseEngineType));
            recorders.put(key, upgraded);
            pendingRecorders.add(upgraded);
            return upgraded;
          }
          MetricRecorder upgraded = cur.withDatabaseEngine(databaseEngineType);
          recorders.put(key, upgraded);
          return upgraded;
        }
        return cur;
      }
      if (pendingRecorders.size() >= TelemetryConstants.MAX_PENDING_RECORDERS) {
        return NullMetricRecorder.INSTANCE;
      }
      PendingRecorder pending =
          new PendingRecorder(key, instanceName, normalizeEngine(databaseEngineType));
      recorders.put(key, pending);
      pendingRecorders.add(pending);
      return pending;
    }
  }

  private MetricRecorder getOrCreateRealRecorder(
      String key,
      CloudSqlInstanceName instanceName,
      String databaseEngineType,
      boolean hasKnownEngine) {
    MetricServiceClient client = this.monitoringClient;
    if (client == null || closed) {
      return NullMetricRecorder.INSTANCE;
    }

    String projectId = instanceName.getProjectId();
    ProjectProvider provider = providers.get(projectId);
    if (provider == null) {
      if (providers.size() >= TelemetryConstants.MAX_PROJECT_PROVIDERS) {
        return NullMetricRecorder.INSTANCE;
      }
      provider =
          providers.computeIfAbsent(
              projectId,
              pid ->
                  new ProjectProvider(
                      pid,
                      client,
                      telemetryExecutor,
                      clientUid,
                      applicationName,
                      clientRegion,
                      computePlatform,
                      connectorVersion,
                      principal,
                      TelemetryConstants.DEFAULT_EXPORT_INTERVAL_MS));
    }
    if (closed) {
      providers.remove(projectId, provider);
      provider.shutdown();
      return NullMetricRecorder.INSTANCE;
    }

    final ProjectProvider resolvedProvider = provider;
    MetricRecorder created =
        recorders.compute(
            key,
            (k, cur) -> {
              if (cur == null || cur instanceof PendingRecorder) {
                return resolvedProvider.createRecorder(
                    projectId,
                    instanceName.getRegionId(),
                    instanceName.getInstanceId(),
                    databaseEngineType);
              }
              if (hasKnownEngine
                  && TelemetryConstants.UNKNOWN_VALUE.equals(cur.getDatabaseEngine())) {
                return cur.withDatabaseEngine(databaseEngineType);
              }
              return cur;
            });
    if (closed) {
      if (created != null) {
        recorders.remove(key, created);
      }
      return NullMetricRecorder.INSTANCE;
    }
    return created == null ? NullMetricRecorder.INSTANCE : created;
  }

  void setRecorderForTests(CloudSqlInstanceName instanceName, MetricRecorder recorder) {
    recorders.put(instanceKey(instanceName), recorder);
  }

  private void runInitialization() {
    if (!enabled || closed) {
      finishInitialization(null, null);
      return;
    }
    MetricServiceClient createdClient = null;
    ScheduledFuture<?> createdReaper = null;
    boolean finished = false;
    try {
      GoogleCredentials creds = credentialFactory.getCredentials();
      if (creds != null && creds.createScopedRequired()) {
        creds =
            creds.createScoped(
                Collections.singletonList(TelemetryConstants.MONITORING_WRITE_SCOPE));
      }

      if (closed) {
        return;
      }

      Function<String, String> metaOverride = metadataFetcherOverride;
      if (!verifyUniverseMatch(creds, metaOverride)) {
        return;
      }

      if (closed) {
        return;
      }

      Function<String, String> metaFetcher =
          metaOverride != null ? metaOverride : TelemetryConstants::queryMetadata;
      String zoneText = metaFetcher.apply(TelemetryConstants.METADATA_ZONE_URL);
      boolean onGce = zoneText != null;
      this.clientUid = UUID.randomUUID().toString();
      this.clientRegion = TelemetryConstants.parseClientRegionFromZone(zoneText);
      if (config.getComputePlatform() != null) {
        this.computePlatform = config.getComputePlatform().getValue();
      } else {
        this.computePlatform = TelemetryConstants.detectComputePlatform(System::getenv, onGce);
      }
      this.principal = TelemetryConstants.detectPrincipal(creds, metaFetcher, onGce);

      ClientFactory factory = clientFactoryOverride;
      if (factory != null) {
        createdClient =
            factory.create(
                creds, effectiveUniverseDomain, config.getAdminQuotaProject(), userAgent);
      } else {
        createdClient = createDefaultMonitoringClient(creds);
      }

      if (closed || createdClient == null) {
        closeQuietly(createdClient);
        createdClient = null;
        return;
      }

      if (telemetryExecutor != null && !telemetryExecutor.isShutdown()) {
        createdReaper =
            telemetryExecutor.scheduleAtFixedRate(
                socketTracker::tick,
                InstrumentedSocket.Tracker.REAP_INTERVAL_MILLIS,
                InstrumentedSocket.Tracker.REAP_INTERVAL_MILLIS,
                TimeUnit.MILLISECONDS);
      }

      final MetricServiceClient clientToPublish = createdClient;
      final ScheduledFuture<?> reaperToPublish = createdReaper;
      createdClient = null;
      createdReaper = null;
      finished = true;
      finishInitialization(clientToPublish, reaperToPublish);
    } catch (Throwable err) {
      if (err instanceof VirtualMachineError) {
        throw (VirtualMachineError) err;
      }
      logger.debug(
          "Built-in metrics exporter failed to initialize: {}", TelemetryConstants.singleLine(err));
      if (createdReaper != null) {
        createdReaper.cancel(false);
      }
      closeQuietly(createdClient);
    } finally {
      if (!finished) {
        finishInitialization(null, null);
      }
    }
  }

  private boolean verifyUniverseMatch(
      GoogleCredentials creds, Function<String, String> metaOverride) {
    if (creds == null) {
      return false;
    }
    if (creds instanceof ComputeEngineCredentials) {
      String gceUniverse = TelemetryConstants.queryMetadataUniverseDomain(metaOverride);
      if (gceUniverse == null || !effectiveUniverseDomain.equals(gceUniverse)) {
        logger.debug(
            "Built-in metrics disabled: GCE metadata universe '{}' does not match configured"
                + " universe '{}'",
            TelemetryConstants.sanitizeForLog(String.valueOf(gceUniverse)),
            TelemetryConstants.sanitizeForLog(effectiveUniverseDomain));
        return false;
      }
    }
    try {
      String credUniverse = creds.getUniverseDomain();
      if (credUniverse != null && !credUniverse.trim().isEmpty()) {
        String normalizedCredUniverse = credUniverse.trim().toLowerCase(Locale.ROOT);
        if (!effectiveUniverseDomain.equals(normalizedCredUniverse)) {
          logger.debug(
              "Built-in metrics disabled: credential universe '{}' does not match configured"
                  + " universe '{}'",
              TelemetryConstants.sanitizeForLog(normalizedCredUniverse),
              TelemetryConstants.sanitizeForLog(effectiveUniverseDomain));
          return false;
        }
      }
    } catch (IOException err) {
      logger.debug(
          "Built-in metrics disabled: failed to verify credential universe domain: {}",
          TelemetryConstants.singleLine(err));
      return false;
    }
    return true;
  }

  private void finishInitialization(
      MetricServiceClient clientToPublish, ScheduledFuture<?> reaperToPublish) {
    List<PendingRecorder> toResolve;
    boolean discardPublished = false;
    synchronized (stateLock) {
      if (closed) {
        discardPublished = true;
        toResolve = new ArrayList<>(pendingRecorders);
        pendingRecorders.clear();
      } else {
        this.monitoringClient = clientToPublish;
        this.reaperFuture = reaperToPublish;
        // Keep pendingRecorders populated until each entry finishes replaying so a concurrent
        // shutdown() observes hasPending == true and waits for initFuture before flushing.
        toResolve = new ArrayList<>(pendingRecorders);
      }
      this.initialized = true;
    }
    if (discardPublished) {
      if (reaperToPublish != null) {
        reaperToPublish.cancel(false);
      }
      closeQuietly(clientToPublish);
      for (PendingRecorder pr : toResolve) {
        recorders.remove(pr.key, pr);
        pr.resolve(NullMetricRecorder.INSTANCE);
      }
      return;
    }
    for (PendingRecorder pr : toResolve) {
      try {
        if (this.monitoringClient == null || closed) {
          recorders.remove(pr.key, pr);
          pr.resolve(NullMetricRecorder.INSTANCE);
        } else {
          MetricRecorder real = createRealRecorderForPending(pr);
          recorders.replace(pr.key, pr, real);
          pr.resolve(real);
        }
      } catch (Throwable err) {
        if (err instanceof VirtualMachineError) {
          throw (VirtualMachineError) err;
        }
        recorders.remove(pr.key, pr);
        pr.resolve(NullMetricRecorder.INSTANCE);
      } finally {
        synchronized (stateLock) {
          pendingRecorders.remove(pr);
        }
      }
    }
  }

  private MetricRecorder createRealRecorderForPending(PendingRecorder pr) {
    MetricServiceClient client = this.monitoringClient;
    if (client == null || closed) {
      return NullMetricRecorder.INSTANCE;
    }
    String projectId = pr.instanceName.getProjectId();
    ProjectProvider provider = providers.get(projectId);
    if (provider == null) {
      if (providers.size() >= TelemetryConstants.MAX_PROJECT_PROVIDERS) {
        return NullMetricRecorder.INSTANCE;
      }
      provider =
          providers.computeIfAbsent(
              projectId,
              pid ->
                  new ProjectProvider(
                      pid,
                      client,
                      telemetryExecutor,
                      clientUid,
                      applicationName,
                      clientRegion,
                      computePlatform,
                      connectorVersion,
                      principal,
                      TelemetryConstants.DEFAULT_EXPORT_INTERVAL_MS));
    }
    if (closed) {
      providers.remove(projectId, provider);
      provider.shutdown();
      return NullMetricRecorder.INSTANCE;
    }
    return provider.createRecorder(
        projectId,
        pr.instanceName.getRegionId(),
        pr.instanceName.getInstanceId(),
        pr.databaseEngine);
  }

  MetricServiceSettings buildMonitoringSettings(GoogleCredentials creds) throws IOException {
    MetricServiceSettings.Builder settings =
        MetricServiceSettings.newBuilder()
            .setCredentialsProvider(FixedCredentialsProvider.create(creds))
            .setUniverseDomain(effectiveUniverseDomain);
    if (config.getAdminQuotaProject() != null && !config.getAdminQuotaProject().isEmpty()) {
      settings.setQuotaProjectId(config.getAdminQuotaProject());
    }
    if (!userAgent.isEmpty()) {
      settings.setHeaderProvider(
          FixedHeaderProvider.create(Collections.singletonMap("user-agent", userAgent)));
    }
    settings
        .createServiceTimeSeriesSettings()
        .setSimpleTimeoutNoRetriesDuration(Duration.ofMillis(TelemetryConstants.EXPORT_TIMEOUT_MS));
    InstantiatingGrpcChannelProvider.Builder transport =
        MetricServiceSettings.defaultGrpcTransportProviderBuilder()
            .setMaxInboundMetadataSize(TelemetryConstants.MAX_INBOUND_METADATA_SIZE);
    settings.setTransportChannelProvider(transport.build());
    return settings.build();
  }

  private MetricServiceClient createDefaultMonitoringClient(GoogleCredentials creds)
      throws IOException {
    return MetricServiceClient.create(buildMonitoringSettings(creds));
  }

  private static void closeQuietly(MetricServiceClient client) {
    if (client != null) {
      try {
        client.close();
      } catch (Exception err) {
        logger.debug(
            "Monitoring client failed to close cleanly: {}", TelemetryConstants.singleLine(err));
      }
    }
  }

  void shutdown() {
    final long shutdownDeadlineNanos =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TelemetryConstants.SHUTDOWN_TIMEOUT_MS);

    // If async initialization (or PendingRecorder replay) is still in flight and buffered early
    // metrics exist, wait within the shutdown budget so they replay onto real providers before
    // final flush.
    if (enabled && !initFuture.isDone()) {
      boolean hasPending;
      synchronized (stateLock) {
        hasPending = !pendingRecorders.isEmpty();
      }
      if (hasPending) {
        long remainingMs =
            Math.max(1L, TimeUnit.NANOSECONDS.toMillis(shutdownDeadlineNanos - System.nanoTime()));
        awaitInitialization(Math.min(TelemetryConstants.INIT_WAIT_TIMEOUT_MS, remainingMs));
      }
    }

    MetricServiceClient client;
    ScheduledFuture<?> reaper;
    List<ProjectProvider> active;
    List<PendingRecorder> remainingPending;
    synchronized (stateLock) {
      closed = true;
      reaper = this.reaperFuture;
      this.reaperFuture = null;
      client = this.monitoringClient;
      this.monitoringClient = null;
      active = new ArrayList<>(providers.values());
      providers.clear();
      recorders.clear();
      remainingPending = new ArrayList<>(pendingRecorders);
      pendingRecorders.clear();
    }
    for (PendingRecorder pr : remainingPending) {
      pr.resolve(NullMetricRecorder.INSTANCE);
    }
    if (reaper != null) {
      reaper.cancel(false);
    }
    socketTracker.tick();

    if (!active.isEmpty()) {
      long remainingMs =
          Math.max(1L, TimeUnit.NANOSECONDS.toMillis(shutdownDeadlineNanos - System.nanoTime()));
      int poolSize = Math.min(active.size(), 8);
      ExecutorService shutdownPool =
          Executors.newFixedThreadPool(
              poolSize,
              r -> {
                Thread t = new Thread(r, "cloud-sql-telemetry-shutdown");
                t.setDaemon(true);
                return t;
              });
      try {
        CountDownLatch latch = new CountDownLatch(active.size());
        for (ProjectProvider p : active) {
          shutdownPool.execute(
              () -> {
                try {
                  CompletableResultCode result = p.shutdown();
                  result.join(remainingMs, TimeUnit.MILLISECONDS);
                } catch (Throwable err) {
                  if (err instanceof VirtualMachineError) {
                    throw (VirtualMachineError) err;
                  }
                  logger.debug(
                      "Built-in metrics provider shutdown failed: {}",
                      TelemetryConstants.singleLine(err));
                } finally {
                  latch.countDown();
                }
              });
        }
        try {
          latch.await(remainingMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
        }
      } finally {
        shutdownPool.shutdownNow();
      }
    }

    closeQuietly(client);

    if (telemetryExecutor != null) {
      telemetryExecutor.shutdown();
      long remainingMs = TimeUnit.NANOSECONDS.toMillis(shutdownDeadlineNanos - System.nanoTime());
      if (remainingMs > 0L) {
        try {
          telemetryExecutor.awaitTermination(Math.min(500L, remainingMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
        }
      }
      telemetryExecutor.shutdownNow();
    }
  }

  /** Owns one OTel SdkMeterProvider per GCP project, scheduled on the telemetry executor. */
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
      ScheduledExecutorService readerExecutor =
          executor instanceof NonTerminatingScheduledExecutorService
              ? executor
              : new NonTerminatingScheduledExecutorService(executor);
      PeriodicMetricReader reader =
          PeriodicMetricReader.builder(exporter)
              .setExecutor(readerExecutor)
              .setInterval(exportIntervalMs, TimeUnit.MILLISECONDS)
              .build();

      // Explicit isolated Resource so OTEL_SERVICE_NAME / OTEL_RESOURCE_ATTRIBUTES never leak.
      Resource resource =
          Resource.create(
              Attributes.of(
                  AttributeKey.stringKey(TelemetryConstants.RESOURCE_TYPE_KEY),
                  TelemetryConstants.MONITORED_RESOURCE));

      SdkMeterProviderBuilder meterProviderBuilder =
          SdkMeterProvider.builder()
              .setResource(resource)
              .registerMetricReader(reader)
              .registerView(
                  InstrumentSelector.builder()
                      .setName(TelemetryConstants.CONNECT_LATENCIES)
                      .build(),
                  View.builder()
                      .setAggregation(
                          explicitBucketHistogram(TelemetryConstants.CONNECT_LATENCY_BUCKETS_MS))
                      .build())
              .registerView(
                  InstrumentSelector.builder()
                      .setName(TelemetryConstants.CONNECTION_DURATIONS)
                      .build(),
                  View.builder()
                      .setAggregation(
                          explicitBucketHistogram(TelemetryConstants.CONNECTION_DURATION_BUCKETS_S))
                      .build());
      disableExemplars(meterProviderBuilder);
      this.meterProvider = meterProviderBuilder.build();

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

    private static void disableExemplars(SdkMeterProviderBuilder builder) {
      try {
        builder.setExemplarFilter(ExemplarFilter.alwaysOff());
      } catch (LinkageError ignored) {
        // ExemplarFilter was stabilized in OpenTelemetry SDK 1.56.0.
      }
    }

    @SuppressWarnings("deprecation")
    private static Aggregation explicitBucketHistogram(List<Double> boundaries) {
      // Binary-compatible across OpenTelemetry SDK 1.14 through 1.68+
      // (ExplicitBucketHistogramOptions
      // was only added in 1.50.0).
      return Aggregation.explicitBucketHistogram(boundaries);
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
      private final String instanceId;
      private final String resourceId;
      private final String region;
      private final String databaseEngine;
      private final AtomicBoolean errorLogged = new AtomicBoolean(false);

      InstanceRecorder(
          String projectId, String region, String instanceId, String databaseEngineType) {
        this.projectId = projectId;
        this.instanceId = instanceId;
        this.resourceId = projectId + ":" + instanceId;
        this.region = region;
        this.databaseEngine =
            (databaseEngineType == null || databaseEngineType.isEmpty())
                ? TelemetryConstants.UNKNOWN_VALUE
                : databaseEngineType;
      }

      @Override
      public MetricRecorder withDatabaseEngine(String databaseEngineType) {
        if (isKnownEngine(databaseEngineType)
            && TelemetryConstants.UNKNOWN_VALUE.equals(this.databaseEngine)) {
          return new InstanceRecorder(projectId, region, instanceId, databaseEngineType);
        }
        return this;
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
          if (err instanceof VirtualMachineError) {
            throw (VirtualMachineError) err;
          }
          if (errorLogged.compareAndSet(false, true)) {
            logger.debug(
                "Built-in metrics error in {}: {}", op, TelemetryConstants.singleLine(err));
          }
        }
      }

      @Override
      public void recordOpenConnection(MetricAttributes attrs) {
        addOpenConnections(attrs, 1L);
      }

      @Override
      public void recordClosedConnection(MetricAttributes attrs) {
        addOpenConnections(attrs, -1L);
      }

      @Override
      public void addOpenConnections(MetricAttributes attrs, long delta) {
        safeRecord(
            "addOpenConnections", () -> openConnections.add(delta, baseAttributes(attrs).build()));
      }

      @Override
      public void recordClosedConnectionCount(MetricAttributes attrs) {
        addClosedConnectionCount(attrs, 1L);
      }

      @Override
      public void addClosedConnectionCount(MetricAttributes attrs, long count) {
        if (count <= 0L) {
          return;
        }
        safeRecord(
            "addClosedConnectionCount",
            () ->
                closedConnectionCount.add(
                    count, baseAttributes(attrs).put(ATTR_STATUS, attrs.getDialStatus()).build()));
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
        addOpenConnectionCount(attrs, 1L);
      }

      @Override
      public void addOpenConnectionCount(MetricAttributes attrs, long count) {
        if (count <= 0L) {
          return;
        }
        safeRecord(
            "addOpenConnectionCount",
            () ->
                openConnectionCount.add(
                    count,
                    baseAttributes(attrs)
                        .put(ATTR_CONNECTION_PART, attrs.getConnectionPart())
                        .put(ATTR_STATUS, attrs.getAttemptStatus())
                        .build()));
      }
    }
  }

  /**
   * Non-blocking aggregator used for connections opened before async telemetry initialization
   * finishes. Aggregates net {@code open_connections} deltas and monotonic counters losslessly in
   * small cardinality-bounded maps (never dropping open/close deltas), caps raw histogram samples,
   * and replays under {@code lock} before publishing {@code delegate} so concurrent closes cannot
   * overtake buffered opens.
   */
  private static final class PendingRecorder implements MetricRecorder {
    private static final class HistogramSample {
      final MetricAttributes attrs;
      final double value;

      HistogramSample(MetricAttributes attrs, double value) {
        this.attrs = attrs;
        this.value = value;
      }
    }

    final String key;
    final CloudSqlInstanceName instanceName;
    final String databaseEngine;
    private final Object lock = new Object();
    private final Map<MetricAttributes, Long> openConnectionDeltas = new HashMap<>();
    private final Map<MetricAttributes, Long> openConnectionCounts = new HashMap<>();
    private final Map<MetricAttributes, Long> closedConnectionCounts = new HashMap<>();
    private final List<HistogramSample> connectLatencySamples = new ArrayList<>();
    private final List<HistogramSample> connectionDurationSamples = new ArrayList<>();
    private boolean resolved = false;
    private volatile MetricRecorder delegate = null;

    PendingRecorder(String key, CloudSqlInstanceName instanceName, String databaseEngine) {
      this.key = key;
      this.instanceName = instanceName;
      this.databaseEngine = databaseEngine;
    }

    void resolve(MetricRecorder target) {
      synchronized (lock) {
        if (resolved) {
          return;
        }
        resolved = true;
        if (target != NullMetricRecorder.INSTANCE) {
          for (Map.Entry<MetricAttributes, Long> entry : openConnectionDeltas.entrySet()) {
            target.addOpenConnections(entry.getKey(), entry.getValue());
          }
          for (Map.Entry<MetricAttributes, Long> entry : openConnectionCounts.entrySet()) {
            target.addOpenConnectionCount(entry.getKey(), entry.getValue());
          }
          for (Map.Entry<MetricAttributes, Long> entry : closedConnectionCounts.entrySet()) {
            target.addClosedConnectionCount(entry.getKey(), entry.getValue());
          }
          for (HistogramSample sample : connectLatencySamples) {
            target.recordConnectLatencies(sample.attrs, sample.value);
          }
          for (HistogramSample sample : connectionDurationSamples) {
            target.recordConnectionDuration(sample.attrs, sample.value);
          }
        }
        openConnectionDeltas.clear();
        openConnectionCounts.clear();
        closedConnectionCounts.clear();
        connectLatencySamples.clear();
        connectionDurationSamples.clear();
        // Publish delegate only after replay completes inside lock so concurrent closes never
        // overtake buffered opens.
        delegate = target;
      }
    }

    @Override
    public MetricRecorder withDatabaseEngine(String databaseEngineType) {
      MetricRecorder current = delegate;
      if (current != null) {
        return current.withDatabaseEngine(databaseEngineType);
      }
      return this;
    }

    @Override
    public String getDatabaseEngine() {
      return databaseEngine;
    }

    @Override
    public void recordOpenConnection(MetricAttributes attrs) {
      addOpenConnections(attrs, 1L);
    }

    @Override
    public void recordClosedConnection(MetricAttributes attrs) {
      addOpenConnections(attrs, -1L);
    }

    @Override
    public void addOpenConnections(MetricAttributes attrs, long delta) {
      MetricRecorder current = delegate;
      if (current != null) {
        current.addOpenConnections(attrs, delta);
        return;
      }
      synchronized (lock) {
        current = delegate;
        if (current == null) {
          if (!resolved) {
            MetricAttributes baseKey =
                MetricAttributes.success(attrs.getAuthType(), attrs.getIpType());
            openConnectionDeltas.merge(baseKey, delta, Long::sum);
          }
          return;
        }
      }
      current.addOpenConnections(attrs, delta);
    }

    @Override
    public void recordClosedConnectionCount(MetricAttributes attrs) {
      addClosedConnectionCount(attrs, 1L);
    }

    @Override
    public void addClosedConnectionCount(MetricAttributes attrs, long count) {
      if (count <= 0L) {
        return;
      }
      MetricRecorder current = delegate;
      if (current != null) {
        current.addClosedConnectionCount(attrs, count);
        return;
      }
      synchronized (lock) {
        current = delegate;
        if (current == null) {
          if (!resolved) {
            closedConnectionCounts.merge(attrs, count, Long::sum);
          }
          return;
        }
      }
      current.addClosedConnectionCount(attrs, count);
    }

    @Override
    public void recordConnectLatencies(MetricAttributes attrs, double latencyMs) {
      MetricRecorder current = delegate;
      if (current != null) {
        current.recordConnectLatencies(attrs, latencyMs);
        return;
      }
      synchronized (lock) {
        current = delegate;
        if (current == null) {
          if (!resolved
              && connectLatencySamples.size() < TelemetryConstants.MAX_PENDING_HISTOGRAM_SAMPLES) {
            connectLatencySamples.add(new HistogramSample(attrs, latencyMs));
          }
          return;
        }
      }
      current.recordConnectLatencies(attrs, latencyMs);
    }

    @Override
    public void recordConnectionDuration(MetricAttributes attrs, double durationSec) {
      MetricRecorder current = delegate;
      if (current != null) {
        current.recordConnectionDuration(attrs, durationSec);
        return;
      }
      synchronized (lock) {
        current = delegate;
        if (current == null) {
          if (!resolved
              && connectionDurationSamples.size()
                  < TelemetryConstants.MAX_PENDING_HISTOGRAM_SAMPLES) {
            connectionDurationSamples.add(new HistogramSample(attrs, durationSec));
          }
          return;
        }
      }
      current.recordConnectionDuration(attrs, durationSec);
    }

    @Override
    public void recordOpenConnectionCount(MetricAttributes attrs) {
      addOpenConnectionCount(attrs, 1L);
    }

    @Override
    public void addOpenConnectionCount(MetricAttributes attrs, long count) {
      if (count <= 0L) {
        return;
      }
      MetricRecorder current = delegate;
      if (current != null) {
        current.addOpenConnectionCount(attrs, count);
        return;
      }
      synchronized (lock) {
        current = delegate;
        if (current == null) {
          if (!resolved) {
            openConnectionCounts.merge(attrs, count, Long::sum);
          }
          return;
        }
      }
      current.addOpenConnectionCount(attrs, count);
    }
  }

  /**
   * Delegating {@link ScheduledExecutorService} wrapper passed to OTel {@link PeriodicMetricReader}
   * so closing one {@link ProjectProvider} never terminates {@link #telemetryExecutor} while other
   * providers are still flushing.
   */
  static final class NonTerminatingScheduledExecutorService implements ScheduledExecutorService {
    private final ScheduledExecutorService delegate;

    NonTerminatingScheduledExecutorService(ScheduledExecutorService delegate) {
      this.delegate = delegate;
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
      return delegate.schedule(command, delay, unit);
    }

    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
      return delegate.schedule(callable, delay, unit);
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(
        Runnable command, long initialDelay, long period, TimeUnit unit) {
      return delegate.scheduleAtFixedRate(command, initialDelay, period, unit);
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(
        Runnable command, long initialDelay, long delay, TimeUnit unit) {
      return delegate.scheduleWithFixedDelay(command, initialDelay, delay, unit);
    }

    @Override
    public void shutdown() {
      // No-op: lifecycle is owned by TelemetryManager, not PeriodicMetricReader.
    }

    @Override
    public List<Runnable> shutdownNow() {
      return Collections.emptyList();
    }

    @Override
    public boolean isShutdown() {
      return false;
    }

    @Override
    public boolean isTerminated() {
      return false;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
      return true;
    }

    @Override
    public <T> Future<T> submit(Callable<T> task) {
      return delegate.submit(task);
    }

    @Override
    public <T> Future<T> submit(Runnable task, T result) {
      return delegate.submit(task, result);
    }

    @Override
    public Future<?> submit(Runnable task) {
      return delegate.submit(task);
    }

    @Override
    public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks)
        throws InterruptedException {
      return delegate.invokeAll(tasks);
    }

    @Override
    public <T> List<Future<T>> invokeAll(
        Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit)
        throws InterruptedException {
      return delegate.invokeAll(tasks, timeout, unit);
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks)
        throws InterruptedException, ExecutionException {
      return delegate.invokeAny(tasks);
    }

    @Override
    public <T> T invokeAny(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit)
        throws InterruptedException, ExecutionException, TimeoutException {
      return delegate.invokeAny(tasks, timeout, unit);
    }

    @Override
    public void execute(Runnable command) {
      delegate.execute(command);
    }
  }
}
