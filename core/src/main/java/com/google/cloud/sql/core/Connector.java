/*
 * Copyright 2023 Google LLC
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

import com.google.cloud.sql.AuthType;
import com.google.cloud.sql.ConnectorConfig;
import com.google.cloud.sql.CredentialFactory;
import com.google.cloud.sql.IpType;
import com.google.cloud.sql.RefreshStrategy;
import com.google.common.base.Strings;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.KeyPair;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Timer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import jnr.unixsocket.UnixSocketAddress;
import jnr.unixsocket.UnixSocketChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class Connector {
  private static final Logger logger = LoggerFactory.getLogger(Connector.class);

  private final ConnectionInfoRepository adminApi;
  private final CredentialFactory instanceCredentialFactory;
  private final ListeningScheduledExecutorService executor;
  private final ListenableFuture<KeyPair> localKeyPair;
  private final long minRefreshDelayMs;

  private final ConcurrentHashMap<ConnectionConfig, MonitoredCache> instances =
      new ConcurrentHashMap<>();
  private final int serverProxyPort;
  private final ConnectorConfig config;
  private static final long SQL_DATA_DOMAIN_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(5);

  private static final class CachedAuthoritativeDnsNames {
    final List<String> dnsNames;
    final Instant expiry;

    CachedAuthoritativeDnsNames(List<String> dnsNames, Instant expiry) {
      this.dnsNames = dnsNames;
      this.expiry = expiry;
    }
  }

  private final SqlDataClient sqlDataClient;
  private final ConcurrentHashMap<String, SqlDataConnState> sqlDataConnState =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, CachedAuthoritativeDnsNames> sqlDataDnsNamesCache =
      new ConcurrentHashMap<>();

  private final InstanceConnectionNameResolver instanceNameResolver;
  private final DnsResolver dnsResolver;
  private final Timer instanceNameResolverTimer;
  private final ProtocolHandler mdxProtocolHandler;
  private final TelemetryManager telemetryManager;

  Connector(
      ConnectorConfig config,
      ConnectionInfoRepositoryFactory connectionInfoRepositoryFactory,
      CredentialFactory instanceCredentialFactory,
      ListeningScheduledExecutorService executor,
      ListenableFuture<KeyPair> localKeyPair,
      long minRefreshDelayMs,
      long refreshTimeoutMs,
      int serverProxyPort,
      DnsResolver dnsResolver,
      ProtocolHandler mdxProtocolHandler) {
    this(
        config,
        connectionInfoRepositoryFactory,
        instanceCredentialFactory,
        executor,
        localKeyPair,
        minRefreshDelayMs,
        refreshTimeoutMs,
        serverProxyPort,
        null,
        dnsResolver,
        mdxProtocolHandler,
        new SqlDataClient(
            config, instanceCredentialFactory, InternalConnectorRegistry.getUserAgents()));
  }

  Connector(
      ConnectorConfig config,
      ConnectionInfoRepositoryFactory connectionInfoRepositoryFactory,
      CredentialFactory instanceCredentialFactory,
      ListeningScheduledExecutorService executor,
      ListenableFuture<KeyPair> localKeyPair,
      long minRefreshDelayMs,
      long refreshTimeoutMs,
      int serverProxyPort,
      InstanceConnectionNameResolver instanceNameResolver,
      DnsResolver dnsResolver,
      ProtocolHandler mdxProtocolHandler,
      SqlDataClient sqlDataClient) {
    this.config = config;
    this.adminApi =
        connectionInfoRepositoryFactory.create(instanceCredentialFactory.create(), config);
    this.instanceNameResolver =
        instanceNameResolver != null
            ? instanceNameResolver
            : new DnsInstanceConnectionNameResolver(dnsResolver, this.adminApi);
    this.instanceCredentialFactory = instanceCredentialFactory;
    this.executor = executor;
    this.localKeyPair = localKeyPair;
    this.minRefreshDelayMs = minRefreshDelayMs;
    this.serverProxyPort = serverProxyPort;
    this.dnsResolver = dnsResolver;
    this.instanceNameResolverTimer = new Timer("InstanceNameResolverTimer", true);
    this.mdxProtocolHandler = mdxProtocolHandler;
    this.sqlDataClient = sqlDataClient;
    this.telemetryManager =
        new TelemetryManager(
            config,
            instanceCredentialFactory,
            executor,
            InternalConnectorRegistry.getUserAgents(),
            InternalConnectorRegistry.getConnectorVersion());
  }

  TelemetryManager getTelemetryManager() {
    return telemetryManager;
  }

  private void recordDialFailure(
      MetricRecorder mr,
      ConnectionConfig config,
      IpType ipType,
      long startTimeNanos,
      Throwable err,
      boolean isRefresh) {
    TelemetryConstants.ClassifiedError classified =
        TelemetryConstants.classifyDialError(err, isRefresh);
    MetricAttributes failAttrs =
        MetricAttributes.failure(
            config.getAuthType(), ipType, classified.connectionPart, classified.status);
    double latencyMs = Math.max(0.0, (System.nanoTime() - startTimeNanos) / 1_000_000.0);
    mr.recordConnectLatencies(failAttrs, latencyMs);
    mr.recordOpenConnectionCount(failAttrs);
  }

  public ConnectorConfig getConfig() {
    return config;
  }

  /** Extracts the Unix socket argument from specified properties object. If unset, returns null. */
  private String getUnixSocketArg(ConnectionConfig config) {
    String unixSocketPath = config.getUnixSocketPath();
    if (unixSocketPath != null) {
      // Get the Unix socket file path from the properties object
      return unixSocketPath;
    } else if (System.getenv("CLOUD_SQL_FORCE_UNIX_SOCKET") != null) {
      // If the deprecated env var is set, warn and use `/cloudsql/INSTANCE_CONNECTION_NAME`
      // A socket factory is provided at this path for GAE, GCF, and Cloud Run
      logger.debug(
          String.format(
              "\"CLOUD_SQL_FORCE_UNIX_SOCKET\" env var has been deprecated. Please use"
                  + " '%s=\"/cloudsql/INSTANCE_CONNECTION_NAME\"' property in your JDBC url"
                  + " instead.",
              ConnectionConfig.UNIX_SOCKET_PROPERTY));
      return "/cloudsql/" + config.getCloudSqlInstance();
    }
    return null; // if unset, default to null
  }

  Socket connect(ConnectionConfig config, long timeoutMs) throws IOException {
    // Connect using the specified Unix socket
    String unixSocket = getUnixSocketArg(config);
    String unixPathSuffix = config.getUnixSocketPathSuffix();
    if (unixSocket != null) {
      // Verify it ends with the correct suffix
      if (unixPathSuffix != null && !unixSocket.endsWith(unixPathSuffix)) {
        unixSocket = unixSocket + unixPathSuffix;
      }
      logger.debug(
          String.format(
              "Connecting to Cloud SQL instance [%s] via unix socket at %s.",
              config.getCloudSqlInstance(), unixSocket));
      UnixSocketAddress socketAddress = new UnixSocketAddress(new File(unixSocket));
      return UnixSocketChannel.open(socketAddress).socket();
    }

    // Wait (bounded) for async telemetry init before starting the dial latency stopwatch so
    // first-dial connect_latencies are never inflated by metadata probes or client setup.
    telemetryManager.awaitInitialization(TelemetryConstants.INIT_WAIT_TIMEOUT_MS);
    final long dialStartNanos = System.nanoTime();
    final ConnectionConfig resolvedConfig = resolveConnectionName(config);
    CloudSqlInstanceName instanceName =
        new CloudSqlInstanceName(resolvedConfig.getCloudSqlInstance());

    if (!resolvedConfig.getIpTypes().isEmpty()
        && resolvedConfig.getIpTypes().get(0) == IpType.SQL_DATA) {
      final MetricRecorder mr =
          telemetryManager.getRecorder(instanceName, TelemetryConstants.UNKNOWN_VALUE);
      SqlDataConnState state =
          sqlDataConnState.computeIfAbsent(
              instanceName.getConnectionName(),
              k ->
                  new SqlDataConnState(
                      config.getConnectorConfig() != null
                          ? config.getConnectorConfig().getResourceExhaustedCooldownPeriod()
                          : this.config.getResourceExhaustedCooldownPeriod()));

      if (state.isAllowed()) {
        if (state.isCooldownActive(Instant.now())) {
          ResourceExhaustedException err =
              new ResourceExhaustedException(
                  String.format(
                      "[%s] Resource exhausted: cooldown active", instanceName.getConnectionName()),
                  state.getLastErr());
          recordDialFailure(mr, resolvedConfig, IpType.SQL_DATA, dialStartNanos, err, false);
          throw err;
        }

        if (!Strings.isNullOrEmpty(resolvedConfig.getDomainName())) {
          try {
            verifySqlDataDomainName(instanceName, resolvedConfig.getDomainName());
          } catch (IOException | RuntimeException err) {
            boolean isRefresh = !(err instanceof SSLHandshakeException);
            recordDialFailure(mr, resolvedConfig, IpType.SQL_DATA, dialStartNanos, err, isRefresh);
            throw err;
          }
        }

        logger.debug(
            String.format(
                "[%s] Attempting SQL Data Service connection.", instanceName.getConnectionName()));

        Socket sqlDataSocket;
        try {
          sqlDataSocket = sqlDataClient.connect(instanceName, timeoutMs);
        } catch (IOException | RuntimeException t) {
          recordDialFailure(mr, resolvedConfig, IpType.SQL_DATA, dialStartNanos, t, false);
          if (ResourceExhaustedTrackingSocket.isResourceExhausted(t)) {
            state.onResourceExhausted(t);
            throw t;
          }
          if (FallbackSocket.isPreconditionFailed(t)) {
            logger.warn(
                String.format(
                    "[%s] SQL Data Service not supported for this instance. "
                        + "Falling back to direct IP.",
                    instanceName.getConnectionName()));
            state.setAllowed(false);
            return connectDirect(resolvedConfig, timeoutMs, System.nanoTime());
          }
          throw t;
        }

        final MetricAttributes sqlDataOkAttrs =
            MetricAttributes.success(resolvedConfig.getAuthType(), IpType.SQL_DATA);
        final InstrumentedSocket.Tracker tracker = telemetryManager.getSocketTracker();
        final SqlDataMetricsTracker sqlDataMetrics =
            new SqlDataMetricsTracker(
                mr, resolvedConfig, sqlDataOkAttrs, dialStartNanos, tracker, System::nanoTime);

        Socket fallbackSocket =
            new FallbackSocket(
                sqlDataSocket,
                () -> connectDirect(resolvedConfig, timeoutMs, System.nanoTime()),
                () -> {
                  logger.warn(
                      String.format(
                          "[%s] SQL Data Service not supported for this instance. "
                              + "Falling back to direct IP.",
                          instanceName.getConnectionName()));
                  state.setAllowed(false);
                },
                sqlDataMetrics::onFailure);

        ResourceExhaustedTrackingSocket trackingSocket =
            new ResourceExhaustedTrackingSocket(
                fallbackSocket,
                state::onResourceExhausted,
                () -> {
                  state.onSuccess();
                  sqlDataMetrics.onSuccess();
                },
                sqlDataMetrics::onFailure,
                sqlDataMetrics::onClose);
        if (mr != NullMetricRecorder.INSTANCE) {
          InstrumentedSocket.Bookkeeping bk =
              tracker.register(trackingSocket, sqlDataMetrics::onAbandoned);
          sqlDataMetrics.attachBookkeeping(bk);
        }
        return trackingSocket;
      }
    }

    return connectDirect(resolvedConfig, timeoutMs, dialStartNanos);
  }

  /** Synchronized lifecycle tracker for deferred SQL Data socket metrics. */
  static final class SqlDataMetricsTracker {
    private final Object lock = new Object();
    private final MetricRecorder recorder;
    private final ConnectionConfig resolvedConfig;
    private final MetricAttributes okAttrs;
    private final long dialStartNanos;
    private final InstrumentedSocket.Tracker tracker;
    private final LongSupplier nanoTimeSupplier;
    private boolean attemptRecorded = false;
    private boolean opened = false;
    private boolean closed = false;
    private long openTimeNanos = 0L;
    private InstrumentedSocket.Bookkeeping bookkeeping = null;

    SqlDataMetricsTracker(
        MetricRecorder recorder,
        ConnectionConfig resolvedConfig,
        MetricAttributes okAttrs,
        long dialStartNanos,
        InstrumentedSocket.Tracker tracker,
        LongSupplier nanoTimeSupplier) {
      this.recorder = recorder;
      this.resolvedConfig = resolvedConfig;
      this.okAttrs = okAttrs;
      this.dialStartNanos = dialStartNanos;
      this.tracker = tracker;
      this.nanoTimeSupplier = nanoTimeSupplier;
    }

    void attachBookkeeping(InstrumentedSocket.Bookkeeping bk) {
      boolean cancelNow = false;
      synchronized (lock) {
        if (closed || (attemptRecorded && !opened)) {
          cancelNow = true;
        } else {
          this.bookkeeping = bk;
        }
      }
      if (cancelNow && tracker != null) {
        tracker.cancel(bk);
      }
    }

    void onSuccess() {
      long now;
      synchronized (lock) {
        if (attemptRecorded) {
          return;
        }
        attemptRecorded = true;
        now = nanoTimeSupplier.getAsLong();
        openTimeNanos = now;
        opened = true;
        recorder.recordOpenConnection(okAttrs);
      }
      recorder.recordConnectLatencies(okAttrs, Math.max(0.0, (now - dialStartNanos) / 1_000_000.0));
      recorder.recordOpenConnectionCount(okAttrs);
    }

    void onFailure(Throwable err) {
      InstrumentedSocket.Bookkeeping bk;
      synchronized (lock) {
        if (attemptRecorded) {
          return;
        }
        attemptRecorded = true;
        bk = bookkeeping;
        bookkeeping = null;
      }
      if (tracker != null) {
        tracker.cancel(bk);
      }
      TelemetryConstants.ClassifiedError classified =
          TelemetryConstants.classifyDialError(err, false);
      MetricAttributes failAttrs =
          MetricAttributes.failure(
              resolvedConfig.getAuthType(),
              IpType.SQL_DATA,
              classified.connectionPart,
              classified.status);
      double latencyMs =
          Math.max(0.0, (nanoTimeSupplier.getAsLong() - dialStartNanos) / 1_000_000.0);
      recorder.recordConnectLatencies(failAttrs, latencyMs);
      recorder.recordOpenConnectionCount(failAttrs);
    }

    void onClose() {
      boolean openedNow = false;
      boolean shouldRecordClose = false;
      long openNanos = 0L;
      long now = 0L;
      InstrumentedSocket.Bookkeeping bk;
      synchronized (lock) {
        if (!attemptRecorded) {
          attemptRecorded = true;
          now = nanoTimeSupplier.getAsLong();
          openTimeNanos = now;
          opened = true;
          openedNow = true;
          recorder.recordOpenConnection(okAttrs);
        }
        bk = bookkeeping;
        bookkeeping = null;
        if (opened && !closed) {
          closed = true;
          openNanos = openTimeNanos;
          shouldRecordClose = true;
        }
      }
      if (tracker != null) {
        tracker.cancel(bk);
      }
      if (openedNow) {
        recorder.recordConnectLatencies(
            okAttrs, Math.max(0.0, (now - dialStartNanos) / 1_000_000.0));
        recorder.recordOpenConnectionCount(okAttrs);
      }
      if (shouldRecordClose) {
        double durationSec =
            Math.max(0.0, (nanoTimeSupplier.getAsLong() - openNanos) / 1_000_000_000.0);
        recorder.recordClosedConnection(okAttrs);
        recorder.recordClosedConnectionCount(okAttrs);
        recorder.recordConnectionDuration(okAttrs, durationSec);
      }
    }

    void onAbandoned() {
      boolean shouldRecordClose = false;
      long openNanos = 0L;
      synchronized (lock) {
        bookkeeping = null;
        if (opened && !closed) {
          closed = true;
          openNanos = openTimeNanos;
          shouldRecordClose = true;
        }
      }
      if (shouldRecordClose) {
        double durationSec =
            Math.max(0.0, (nanoTimeSupplier.getAsLong() - openNanos) / 1_000_000_000.0);
        recorder.recordClosedConnection(okAttrs);
        recorder.recordClosedConnectionCount(okAttrs);
        recorder.recordConnectionDuration(okAttrs, durationSec);
      }
    }
  }

  private Socket connectDirect(
      ConnectionConfig resolvedForMetrics, long timeoutMs, long startTimeNanos) throws IOException {
    CloudSqlInstanceName instanceName =
        new CloudSqlInstanceName(resolvedForMetrics.getCloudSqlInstance());
    IpType firstRequested =
        resolvedForMetrics.getIpTypes().isEmpty()
            ? IpType.PUBLIC
            : resolvedForMetrics.getIpTypes().get(0);
    IpType preMetadataIpType = firstRequested == IpType.SQL_DATA ? null : firstRequested;
    MetricRecorder mr =
        telemetryManager.getRecorder(instanceName, TelemetryConstants.UNKNOWN_VALUE);

    MonitoredCache instance;
    ConnectionMetadata metadata;
    try {
      instance = getConnectionResolved(resolvedForMetrics);
      metadata = instance.getConnectionMetadata(timeoutMs);
    } catch (RuntimeException e) {
      recordDialFailure(mr, resolvedForMetrics, preMetadataIpType, startTimeNanos, e, true);
      throw e;
    }
    ConnectionConfig resolvedConfig = instance.getConfig();
    CloudSqlInstanceName resolvedInstanceName =
        new CloudSqlInstanceName(resolvedConfig.getCloudSqlInstance());

    mr =
        telemetryManager.getRecorder(
            resolvedInstanceName,
            TelemetryConstants.detectDatabaseEngineType(metadata.getDatabaseVersion()));
    IpType effectiveIpType =
        metadata.getResolvedIpType() != null ? metadata.getResolvedIpType() : preMetadataIpType;

    try {
      SSLSocket socket = dialDirectSocket(resolvedConfig, metadata, 0);
      if (resolvedConfig.getAuthType() == AuthType.IAM && metadata.isPostgres()) {
        socket = new PostgresSocket(socket, instance::recordIamPrincipal);
      }

      String connectedIp =
          socket.getInetAddress() != null
              ? socket.getInetAddress().getHostAddress()
              : resolvedConfig.getCloudSqlInstance();
      logger.debug(String.format("[%s] Connected to instance successfully.", connectedIp));

      long openTimeNanos = System.nanoTime();
      MetricAttributes okAttrs =
          MetricAttributes.success(resolvedConfig.getAuthType(), effectiveIpType);
      mr.recordConnectLatencies(
          okAttrs, Math.max(0.0, (openTimeNanos - startTimeNanos) / 1_000_000.0));
      mr.recordOpenConnectionCount(okAttrs);
      SSLSocket resultSocket = socket;
      if (mr != NullMetricRecorder.INSTANCE) {
        resultSocket =
            new InstrumentedSocket(
                socket, mr, okAttrs, openTimeNanos, telemetryManager.getSocketTracker());
      }
      instance.addSocket(resultSocket);
      return resultSocket;
    } catch (IOException | RuntimeException e) {
      recordDialFailure(mr, resolvedConfig, effectiveIpType, startTimeNanos, e, false);
      if (e instanceof IOException) {
        logger.debug(
            String.format(
                "[%s] Socket connection failed! Trigger a refresh.",
                resolvedConfig.getCloudSqlInstance()));
        instance.forceRefresh();
      }
      throw e;
    }
  }

  SSLSocket dialDirectSocket(ConnectionConfig config, ConnectionMetadata metadata, int timeoutMs)
      throws IOException {
    List<String> preferredIps = metadata.getPreferredIpAddresses();
    List<String> targets = new ArrayList<>();

    // If a domain name was used to connect, resolve it to an IP address
    if (!Strings.isNullOrEmpty(config.getDomainName())) {
      try {
        List<InetAddress> addrs = dnsResolver.resolveHost(config.getDomainName());
        if (addrs != null && !addrs.isEmpty()) {
          logger.debug(
              String.format(
                  "[%s] custom DNS name %s resolved to %s, using it to connect",
                  config.getCloudSqlInstance(),
                  config.getDomainName(),
                  addrs.get(0).getHostAddress()));
          for (InetAddress addr : addrs) {
            targets.add(addr.getHostAddress());
          }
        } else {
          logger.debug(
              String.format(
                  "[%s] custom DNS name %s resolved but returned no entries, using %s from"
                      + " instance metadata",
                  config.getCloudSqlInstance(),
                  config.getDomainName(),
                  preferredIps.isEmpty() ? "<none>" : preferredIps.get(0)));
          targets.addAll(preferredIps);
        }
      } catch (UnknownHostException e) {
        logger.debug(
            String.format(
                "[%s] custom DNS name %s did not resolve to an IP address: %s, using %s from"
                    + " instance metadata",
                config.getCloudSqlInstance(),
                config.getDomainName(),
                e.getMessage(),
                preferredIps.isEmpty() ? "<none>" : preferredIps.get(0)));
        targets.addAll(preferredIps);
      }
    } else {
      targets.addAll(preferredIps);
    }

    if (targets.isEmpty()) {
      throw new IOException(
          String.format(
              "[%s] No target IP addresses available for connection.",
              config.getCloudSqlInstance()));
    }

    long deadlineNanos =
        timeoutMs > 0 ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs) : 0L;
    IOException lastEx = null;
    SSLSocket socket = null;
    for (String targetIp : targets) {
      int attemptTimeoutMs = timeoutMs;
      if (timeoutMs > 0) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
          if (lastEx == null) {
            lastEx =
                new SocketTimeoutException(
                    String.format(
                        "[%s] Timed out waiting to connect to instance.",
                        config.getCloudSqlInstance()));
          }
          break;
        }
        attemptTimeoutMs =
            (int)
                Math.min(
                    Integer.MAX_VALUE, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
      }
      logger.debug(String.format("[%s] Connecting to instance.", targetIp));
      try {
        socket = (SSLSocket) metadata.getSslContext().getSocketFactory().createSocket();
        socket.setKeepAlive(true);
        socket.setTcpNoDelay(true);
        if (attemptTimeoutMs > 0) {
          socket.setSoTimeout(attemptTimeoutMs);
        }
        socket.connect(new InetSocketAddress(targetIp, serverProxyPort), attemptTimeoutMs);
        socket.startHandshake();
        lastEx = null; // success
        break;
      } catch (IOException e) {
        logger.debug(String.format("[%s] Connection failed: %s", targetIp, e.getMessage()));
        if (lastEx == null) {
          lastEx = e;
        } else {
          lastEx.addSuppressed(e);
        }
        if (socket != null) {
          try {
            socket.close();
          } catch (IOException ce) {
            // ignore
          }
        }
      }
    }

    if (lastEx != null) {
      throw lastEx;
    }

    if (metadata.isMdxClientProtocolTypeSupport()
        && !Strings.isNullOrEmpty(config.getMdxClientProtocolType())) {
      try {
        socket = mdxProtocolHandler.connect(socket, config.getMdxClientProtocolType());
      } catch (IOException | RuntimeException e) {
        try {
          socket.close();
        } catch (IOException suppressed) {
          e.addSuppressed(suppressed);
        }
        throw e;
      }
    }
    return socket;
  }

  MonitoredCache getConnection(final ConnectionConfig config) {
    return getConnectionResolved(resolveConnectionName(config));
  }

  MonitoredCache getConnectionResolved(final ConnectionConfig updatedConfig) {
    // If the cache entry doesn't exist, or if the cache entry is closed,
    // replace it.
    MonitoredCache instance =
        instances.compute(
            updatedConfig,
            (k, v) ->
                v != null && !v.isClosed()
                    ? v
                    : new MonitoredCache(
                        createConnectionInfo(updatedConfig),
                        instanceNameResolverTimer,
                        this::resolveDomain));

    // If the client certificate has expired (as when the computer goes to
    // sleep, and the refresh cycle cannot run), force a refresh immediately.
    // The TLS handshake will not fail on an expired client certificate. It's
    // not until the first read where the client cert error will be surfaced.
    // So check that the certificate is valid before proceeding.
    instance.refreshIfExpired();

    return instance;
  }

  /**
   * Updates the ConnectionConfig to ensure that the cloudSqlInstance field is set, resolving the
   * domainName using the InstanceNameResolver.
   *
   * @param config the configuration to resolve.
   * @return a ConnectionConfig guaranteed to have the CloudSqlInstance field set.
   */
  private ConnectionConfig resolveConnectionName(ConnectionConfig config) {
    // If domainName is not set, return the original configuration unmodified.
    if (Strings.isNullOrEmpty(config.getDomainName())) {
      return config;
    }

    // If both domainName and cloudSqlInstance are set, ignore the domain name. Return a new
    // configuration with domainName set to null.
    if (!Strings.isNullOrEmpty(config.getCloudSqlInstance())) {
      return config.withDomainName(null);
    }

    // If only domainName is set, resolve the domain name.
    try {
      final CloudSqlInstanceName name = resolveDomain(config);
      return config.withCloudSqlInstance(name.getConnectionName());
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(
          String.format("Cloud SQL connection name is invalid: \"%s\"", config.getDomainName()), e);
    }
  }

  private CloudSqlInstanceName resolveDomain(ConnectionConfig config) {
    final String unresolvedName = config.getDomainName();
    final CloudSqlInstanceName name;
    final Function<String, String> resolver = config.getConnectorConfig().getInstanceNameResolver();
    if (resolver != null) {
      name = instanceNameResolver.resolve(resolver.apply(unresolvedName));
    } else {
      name = instanceNameResolver.resolve(unresolvedName);
    }
    return name;
  }

  private ConnectionInfoCache createConnectionInfo(ConnectionConfig config) {
    logger.debug(
        String.format("[%s] Connection info added to cache.", config.getCloudSqlInstance()));
    PostgresSocket.ProbeDialer probeDialer =
        (metadata, timeoutMs) -> dialDirectSocket(config, metadata, timeoutMs);
    if (config.getConnectorConfig().getRefreshStrategy() == RefreshStrategy.LAZY) {
      // Resolve the key operation immediately.
      KeyPair keyPair = null;
      try {
        keyPair = localKeyPair.get();
      } catch (InterruptedException | ExecutionException e) {
        throw new RuntimeException(e);
      }
      return new LazyRefreshConnectionInfoCache(
          config, adminApi, instanceCredentialFactory, keyPair, probeDialer);

    } else {
      return new RefreshAheadConnectionInfoCache(
          config,
          adminApi,
          instanceCredentialFactory,
          executor,
          localKeyPair,
          minRefreshDelayMs,
          probeDialer);
    }
  }

  /**
   * Verifies that a DNS-resolved {@code domainName} appears in the target instance's authoritative
   * Admin API {@code ConnectSettings} metadata before opening a {@code SQL_DATA} gRPC session.
   */
  private void verifySqlDataDomainName(CloudSqlInstanceName instanceName, String domainName)
      throws IOException {
    String key = instanceName.getConnectionName();
    Instant now = Instant.now();
    CachedAuthoritativeDnsNames cached = sqlDataDnsNamesCache.get(key);
    if (cached != null
        && now.isBefore(cached.expiry)
        && InstanceCheckingTrustManger.isAuthorizedDomainName(domainName, cached.dnsNames, null)) {
      return;
    }

    List<String> authoritativeDnsNames = adminApi.getAuthoritativeDnsNames(instanceName);
    if (!InstanceCheckingTrustManger.isAuthorizedDomainName(
        domainName, authoritativeDnsNames, null)) {
      throw new SSLHandshakeException(
          String.format(
              "Domain name '%s' is not in authorized DNS names for Cloud SQL instance %s",
              domainName, instanceName.getConnectionName()));
    }
    sqlDataDnsNamesCache.put(
        key,
        new CachedAuthoritativeDnsNames(
            authoritativeDnsNames, Instant.now().plusMillis(SQL_DATA_DOMAIN_CACHE_TTL_MS)));
  }

  private CloudSqlInstanceName resolveInstanceNameForMetricsNonBlocking(
      ConnectionConfig config, ConnectionMetadata metadata) {
    if (metadata != null && metadata.getInstanceName() != null) {
      return metadata.getInstanceName();
    }
    if (!Strings.isNullOrEmpty(config.getCloudSqlInstance())) {
      return new CloudSqlInstanceName(config.getCloudSqlInstance());
    }
    return null;
  }

  Runnable recordExternalConnectionOpen(
      ConnectionConfig config, ConnectionMetadata metadata, long startTimeNanos) {
    try {
      long openTimeNanos = System.nanoTime();
      CloudSqlInstanceName instanceName =
          resolveInstanceNameForMetricsNonBlocking(config, metadata);
      if (instanceName == null) {
        return () -> {};
      }
      String engine =
          metadata != null
              ? TelemetryConstants.detectDatabaseEngineType(metadata.getDatabaseVersion())
              : TelemetryConstants.UNKNOWN_VALUE;
      // Never block Netty event-loop threads on first-time HTTP/gRPC telemetry init; if init is
      // still in flight, TelemetryManager returns a bounded PendingRecorder that replays once
      // async initialization completes.
      MetricRecorder mr = telemetryManager.getRecorder(instanceName, engine, false);
      IpType effectiveIpType =
          (metadata != null && metadata.getResolvedIpType() != null)
              ? metadata.getResolvedIpType()
              : (config.getIpTypes().isEmpty() ? IpType.PUBLIC : config.getIpTypes().get(0));
      MetricAttributes okAttrs = MetricAttributes.success(config.getAuthType(), effectiveIpType);
      mr.recordOpenConnection(okAttrs);
      mr.recordConnectLatencies(
          okAttrs, Math.max(0.0, (openTimeNanos - startTimeNanos) / 1_000_000.0));
      mr.recordOpenConnectionCount(okAttrs);
      AtomicBoolean closed = new AtomicBoolean(false);
      return () -> {
        if (!closed.compareAndSet(false, true)) {
          return;
        }
        try {
          double durationSec = Math.max(0.0, (System.nanoTime() - openTimeNanos) / 1_000_000_000.0);
          mr.recordClosedConnection(okAttrs);
          mr.recordClosedConnectionCount(okAttrs);
          mr.recordConnectionDuration(okAttrs, durationSec);
        } catch (Throwable err) {
          if (err instanceof VirtualMachineError) {
            throw (VirtualMachineError) err;
          }
          logger.debug(
              "Built-in metrics failed to record external connection close: {}",
              TelemetryConstants.singleLine(err));
        }
      };
    } catch (Throwable err) {
      if (err instanceof VirtualMachineError) {
        throw (VirtualMachineError) err;
      }
      logger.debug(
          "Built-in metrics failed to record external connection open: {}",
          TelemetryConstants.singleLine(err));
      return () -> {};
    }
  }

  void recordExternalConnectionFailure(
      ConnectionConfig config,
      ConnectionMetadata metadata,
      long startTimeNanos,
      Throwable err,
      boolean isRefresh) {
    try {
      CloudSqlInstanceName instanceName =
          resolveInstanceNameForMetricsNonBlocking(config, metadata);
      if (instanceName == null) {
        return;
      }
      String engine =
          metadata != null
              ? TelemetryConstants.detectDatabaseEngineType(metadata.getDatabaseVersion())
              : TelemetryConstants.UNKNOWN_VALUE;
      MetricRecorder mr = telemetryManager.getRecorder(instanceName, engine, false);
      IpType effectiveIpType =
          (metadata != null && metadata.getResolvedIpType() != null)
              ? metadata.getResolvedIpType()
              : (config.getIpTypes().isEmpty() ? IpType.PUBLIC : config.getIpTypes().get(0));
      recordDialFailure(mr, config, effectiveIpType, startTimeNanos, err, isRefresh);
    } catch (Throwable recordErr) {
      if (recordErr instanceof VirtualMachineError) {
        throw (VirtualMachineError) recordErr;
      }
      // Never mask original connection error if metrics fail or instance name could not resolve.
    }
  }

  public void close() {
    logger.debug("Close all connections and remove them from cache.");
    this.instanceNameResolverTimer.cancel();
    this.instances.forEach((key, c) -> c.close());
    this.instances.clear();
    this.sqlDataConnState.clear();
    this.sqlDataDnsNamesCache.clear();
    this.sqlDataClient.close();
    this.telemetryManager.shutdown();
  }
}
