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

import com.google.api.Distribution;
import com.google.api.Metric;
import com.google.api.MetricDescriptor;
import com.google.api.MonitoredResource;
import com.google.api.gax.grpc.GrpcCallContext;
import com.google.api.gax.rpc.ApiCallContext;
import com.google.api.gax.rpc.ApiException;
import com.google.api.gax.rpc.ErrorDetails;
import com.google.cloud.monitoring.v3.MetricServiceClient;
import com.google.monitoring.v3.CreateTimeSeriesRequest;
import com.google.monitoring.v3.Point;
import com.google.monitoring.v3.ProjectName;
import com.google.monitoring.v3.TimeInterval;
import com.google.monitoring.v3.TimeSeries;
import com.google.monitoring.v3.TypedValue;
import com.google.protobuf.Timestamp;
import com.google.rpc.ErrorInfo;
import io.grpc.Status;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.MetricDataType;
import io.opentelemetry.sdk.metrics.data.SumData;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * In-house OpenTelemetry {@link MetricExporter} writing Google-owned {@code
 * cloudsql.googleapis.com/client/connector/*} metrics via {@code CreateServiceTimeSeries}.
 *
 * <p>Strictly fail-open and quiet: swallows all export errors, applies two-tier jittered
 * exponential backoff, emits at most one single-line warning per process on permanent errors, and
 * leaves the shared {@link MetricServiceClient} open on {@link #shutdown()}.
 */
final class ServiceTimeSeriesExporter implements MetricExporter {
  private static final Logger logger = LoggerFactory.getLogger(ServiceTimeSeriesExporter.class);

  private static final AtomicBoolean permanentErrorWarned = new AtomicBoolean(false);
  static volatile Consumer<String> warnSink = logger::warn;

  static void resetPermanentErrorWarningForTests() {
    permanentErrorWarned.set(false);
  }

  static void resetWarnSinkForTests() {
    warnSink = logger::warn;
  }

  private final String projectId;
  private final String safeProjectId;
  private final String projectName;
  private final MetricServiceClient client;
  private final String principal;
  private final long permanentInitialBackoffMs;
  private final long permanentMaxBackoffMs;
  private final long transientInitialBackoffMs;
  private final long transientMaxBackoffMs;
  private final LongSupplier nanoTimeSupplier;

  private final Object stateLock = new Object();
  private boolean exportedOnce = false;
  private String lastErr = "";
  private long backoffMs = 0L;
  private boolean permanent = false;
  private boolean suspended = false;
  private long suspendedUntilNanos = 0L;

  ServiceTimeSeriesExporter(String projectId, MetricServiceClient client, String principal) {
    this(
        projectId,
        client,
        principal,
        TelemetryConstants.PERMANENT_EXPORT_ERROR_INITIAL_BACKOFF_MS,
        TelemetryConstants.PERMANENT_EXPORT_ERROR_MAX_BACKOFF_MS,
        TelemetryConstants.TRANSIENT_EXPORT_ERROR_INITIAL_BACKOFF_MS,
        TelemetryConstants.TRANSIENT_EXPORT_ERROR_MAX_BACKOFF_MS,
        System::nanoTime);
  }

  ServiceTimeSeriesExporter(
      String projectId,
      MetricServiceClient client,
      String principal,
      long permanentInitialBackoffMs,
      long permanentMaxBackoffMs,
      long transientInitialBackoffMs,
      long transientMaxBackoffMs) {
    this(
        projectId,
        client,
        principal,
        permanentInitialBackoffMs,
        permanentMaxBackoffMs,
        transientInitialBackoffMs,
        transientMaxBackoffMs,
        System::nanoTime);
  }

  ServiceTimeSeriesExporter(
      String projectId,
      MetricServiceClient client,
      String principal,
      long permanentInitialBackoffMs,
      long permanentMaxBackoffMs,
      long transientInitialBackoffMs,
      long transientMaxBackoffMs,
      LongSupplier nanoTimeSupplier) {
    this.projectId = projectId;
    this.safeProjectId = TelemetryConstants.sanitizeForLog(projectId);
    this.projectName = ProjectName.of(projectId).toString();
    this.client = client;
    this.principal = principal == null ? "" : principal;
    this.permanentInitialBackoffMs = permanentInitialBackoffMs;
    this.permanentMaxBackoffMs = permanentMaxBackoffMs;
    this.transientInitialBackoffMs = transientInitialBackoffMs;
    this.transientMaxBackoffMs = transientMaxBackoffMs;
    this.nanoTimeSupplier = nanoTimeSupplier == null ? System::nanoTime : nanoTimeSupplier;
  }

  @Override
  public CompletableResultCode export(Collection<MetricData> metrics) {
    synchronized (stateLock) {
      if (suspended) {
        if (nanoTimeSupplier.getAsLong() - suspendedUntilNanos < 0L) {
          return CompletableResultCode.ofSuccess();
        }
        suspended = false;
      }
    }
    List<TimeSeries> series = toTimeSeries(metrics);
    if (series.isEmpty()) {
      return CompletableResultCode.ofSuccess();
    }
    long deadlineNanos =
        nanoTimeSupplier.getAsLong()
            + TimeUnit.MILLISECONDS.toNanos(TelemetryConstants.EXPORT_TIMEOUT_MS);
    try {
      for (int i = 0; i < series.size(); i += TelemetryConstants.MAX_BATCH_WRITE) {
        long remainingNanos = deadlineNanos - nanoTimeSupplier.getAsLong();
        if (i > 0 && remainingNanos <= 0L) {
          logger.debug(
              "[{}] built-in metrics export overall deadline reached after {} of {} time series;"
                  + " skipping remaining batches",
              safeProjectId,
              i,
              series.size());
          handleExportSuccess();
          return CompletableResultCode.ofSuccess();
        }
        int end = Math.min(series.size(), i + TelemetryConstants.MAX_BATCH_WRITE);
        CreateTimeSeriesRequest request =
            CreateTimeSeriesRequest.newBuilder()
                .setName(projectName)
                .addAllTimeSeries(series.subList(i, end))
                .build();
        long rpcTimeoutNanos =
            Math.max(
                1L,
                Math.min(
                    remainingNanos,
                    TimeUnit.MILLISECONDS.toNanos(TelemetryConstants.EXPORT_TIMEOUT_MS)));
        ApiCallContext callContext =
            GrpcCallContext.createDefault().withTimeoutDuration(Duration.ofNanos(rpcTimeoutNanos));
        client.createServiceTimeSeriesCallable().call(request, callContext);
      }
      handleExportSuccess();
    } catch (Throwable err) {
      if (err instanceof VirtualMachineError) {
        throw (VirtualMachineError) err;
      }
      handleExportError(err);
    }
    // Always report success to OTel PeriodicMetricReader so it never logs stack traces.
    return CompletableResultCode.ofSuccess();
  }

  private void handleExportSuccess() {
    synchronized (stateLock) {
      if (!exportedOnce) {
        logger.debug("[{}] built-in metrics: first export succeeded", safeProjectId);
        exportedOnce = true;
      }
      if (!lastErr.isEmpty()) {
        logger.debug("[{}] built-in metrics export recovered", safeProjectId);
        lastErr = "";
      }
      backoffMs = 0L;
      suspended = false;
    }
  }

  void handleExportError(Throwable err) {
    List<Throwable> chain = TelemetryConstants.collectChain(err);
    for (Throwable t : chain) {
      if (t instanceof InterruptedException) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    Status.Code grpcCode = TelemetryConstants.extractGrpcCode(chain);
    if (grpcCode == Status.Code.CANCELLED) {
      return;
    }
    String errStr = TelemetryConstants.singleLine(err);
    if (errStr.contains("written more frequently than the maximum sampling period")) {
      logger.debug(
          "[{}] built-in metrics final flush dropped by Monitoring API (30s minimum write"
              + " interval): {}",
          safeProjectId,
          errStr);
      return;
    }

    boolean hasTimeoutCause = false;
    for (Throwable t : chain) {
      if (t instanceof SocketTimeoutException || t instanceof TimeoutException) {
        hasTimeoutCause = true;
        break;
      }
    }
    boolean isPermanent =
        !(grpcCode == Status.Code.UNAUTHENTICATED && hasTimeoutCause)
            && (grpcCode == Status.Code.PERMISSION_DENIED
                || grpcCode == Status.Code.UNAUTHENTICATED
                || grpcCode == Status.Code.NOT_FOUND
                || grpcCode == Status.Code.FAILED_PRECONDITION);

    long initial = isPermanent ? permanentInitialBackoffMs : transientInitialBackoffMs;
    long maxBackoff = isPermanent ? permanentMaxBackoffMs : transientMaxBackoffMs;
    long appliedBackoffMs;
    boolean shouldDebugLog;
    synchronized (stateLock) {
      if (this.permanent != isPermanent) {
        this.backoffMs = 0L;
        this.permanent = isPermanent;
      }
      this.backoffMs = nextBackoff(this.backoffMs, initial, maxBackoff);
      appliedBackoffMs = this.backoffMs;
      this.suspended = true;
      this.suspendedUntilNanos =
          nanoTimeSupplier.getAsLong() + TimeUnit.MILLISECONDS.toNanos(jitter(backoffMs));
      shouldDebugLog = !errStr.equals(this.lastErr);
      if (shouldDebugLog) {
        this.lastErr = errStr;
      }
    }

    String hint = TelemetryConstants.sanitizeForLog(remediationHint(err, chain, grpcCode));
    if (isPermanent && permanentErrorWarned.compareAndSet(false, true)) {
      warnSink.accept(
          String.format(
              "cloud-sql-java-connector: built-in metrics export failed for project %s: %s. %s"
                  + " Retries back off exponentially up to %ds; further failures are reported via"
                  + " debug logging only.",
              safeProjectId, errStr, hint, TimeUnit.MILLISECONDS.toSeconds(permanentMaxBackoffMs)));
    }
    if (shouldDebugLog) {
      if (isPermanent) {
        logger.debug(
            "[{}] built-in metrics export failed, suspending export (backoff {}ms, max {}ms): {}."
                + " {}",
            safeProjectId,
            appliedBackoffMs,
            maxBackoff,
            errStr,
            hint);
      } else {
        logger.debug(
            "[{}] built-in metrics export failed, retrying with backoff ({}ms, max {}ms): {}",
            safeProjectId,
            appliedBackoffMs,
            maxBackoff,
            errStr);
      }
    }
  }

  long getBackoffMsForTests() {
    synchronized (stateLock) {
      return backoffMs;
    }
  }

  String remediationHint(Throwable err, List<Throwable> chain, Status.Code grpcCode) {
    String safePrincipal = TelemetryConstants.sanitizeForLog(principal);
    String who =
        safePrincipal.isEmpty()
            ? "the identity used by the connector"
            : "principal " + safePrincipal;
    ErrorInfo errorInfo = extractErrorInfo(chain);
    String errLower = TelemetryConstants.singleLine(err).toLowerCase(Locale.ROOT);
    String hint;
    if (grpcCode == Status.Code.PERMISSION_DENIED
        && ((errorInfo != null && "ACCESS_TOKEN_SCOPE_INSUFFICIENT".equals(errorInfo.getReason()))
            || errLower.contains("insufficient authentication scopes"))) {
      hint =
          "To fix, include the "
              + TelemetryConstants.MONITORING_WRITE_SCOPE
              + " (or cloud-platform) scope in the credentials passed to the connector, for "
              + who
              + ".";
    } else if ((errorInfo != null && "SERVICE_DISABLED".equals(errorInfo.getReason()))
        || errLower.contains("service_disabled")
        || errLower.contains("cloud monitoring api has not been used")) {
      String billedProject =
          TelemetryConstants.sanitizeForLog(
              extractServiceDisabledProject(errorInfo, safeProjectId));
      hint =
          "To fix, enable the Cloud Monitoring API (monitoring.googleapis.com) on project "
              + billedProject
              + ".";
    } else if (errLower.contains("universe domain")) {
      hint =
          "To fix, make sure the credentials passed to the connector belong to the same universe"
              + " domain as the Connector (see cloudSqlUniverseDomain).";
    } else {
      hint =
          "To fix, grant roles/monitoring.metricWriter on project "
              + safeProjectId
              + " to "
              + who
              + ".";
    }
    return hint
        + " To turn built-in metrics off, set cloudSqlEnableBuiltInMetrics=false or call"
        + " ConnectorConfig.Builder#withEnableBuiltInMetrics(false).";
  }

  private static ErrorInfo extractErrorInfo(List<Throwable> chain) {
    for (Throwable t : chain) {
      if (t instanceof ApiException) {
        ErrorDetails details = ((ApiException) t).getErrorDetails();
        if (details != null && details.getErrorInfo() != null) {
          return details.getErrorInfo();
        }
      }
    }
    return null;
  }

  private static String extractServiceDisabledProject(ErrorInfo info, String fallback) {
    if (info != null) {
      String containerInfo = info.getMetadataMap().get("containerInfo");
      if (containerInfo != null && !containerInfo.isEmpty()) {
        return containerInfo;
      }
      String consumer = info.getMetadataMap().get("consumer");
      if (consumer != null && !consumer.isEmpty()) {
        return consumer.startsWith("projects/")
            ? consumer.substring("projects/".length())
            : consumer;
      }
    }
    return fallback;
  }

  private static long nextBackoff(long prev, long initial, long max) {
    if (prev <= 0L) {
      return Math.min(initial, max);
    }
    return Math.min(2L * prev, max);
  }

  private static long jitter(long ms) {
    double factor =
        1.0
            + TelemetryConstants.BACKOFF_JITTER
                * (2.0 * ThreadLocalRandom.current().nextDouble() - 1.0);
    return Math.max(0L, Math.round(ms * factor));
  }

  List<TimeSeries> toTimeSeries(Collection<MetricData> metrics) {
    List<TimeSeries> result = new ArrayList<>();
    for (MetricData md : metrics) {
      String metricType = TelemetryConstants.METRIC_PREFIX + "/" + md.getName();
      if (!TelemetryConstants.EXPORTED_METRIC_TYPES.contains(metricType)) {
        continue;
      }
      String unit = md.getUnit() == null ? "" : md.getUnit();
      MetricDataType type = md.getType();
      if (type == MetricDataType.LONG_SUM) {
        SumData<LongPointData> sumData = md.getLongSumData();
        boolean monotonic = sumData.isMonotonic();
        MetricDescriptor.MetricKind kind =
            monotonic ? MetricDescriptor.MetricKind.CUMULATIVE : MetricDescriptor.MetricKind.GAUGE;
        for (LongPointData pt : sumData.getPoints()) {
          TimeSeries ts = buildLongSeries(metricType, unit, kind, monotonic, pt);
          if (ts != null) {
            result.add(ts);
          }
        }
      } else if (type == MetricDataType.HISTOGRAM) {
        for (HistogramPointData pt : md.getHistogramData().getPoints()) {
          TimeSeries ts = buildHistogramSeries(metricType, unit, pt);
          if (ts != null) {
            result.add(ts);
          }
        }
      }
    }
    return result;
  }

  private static TimeSeries buildLongSeries(
      String metricType,
      String unit,
      MetricDescriptor.MetricKind kind,
      boolean cumulative,
      LongPointData pt) {
    Map<String, String> metricLabels = new HashMap<>();
    Map<String, String> resourceLabels = new HashMap<>();
    if (!splitAttributes(pt.getAttributes(), metricLabels, resourceLabels)) {
      return null;
    }

    TimeInterval interval =
        cumulative
            ? cumulativeInterval(pt.getStartEpochNanos(), pt.getEpochNanos())
            : TimeInterval.newBuilder().setEndTime(toTimestamp(pt.getEpochNanos())).build();
    Point point =
        Point.newBuilder()
            .setInterval(interval)
            .setValue(TypedValue.newBuilder().setInt64Value(pt.getValue()).build())
            .build();
    return TimeSeries.newBuilder()
        .setMetric(Metric.newBuilder().setType(metricType).putAllLabels(metricLabels).build())
        .setResource(
            MonitoredResource.newBuilder()
                .setType(TelemetryConstants.MONITORED_RESOURCE)
                .putAllLabels(resourceLabels)
                .build())
        .setMetricKind(kind)
        .setUnit(unit)
        .addPoints(point)
        .build();
  }

  private static TimeSeries buildHistogramSeries(
      String metricType, String unit, HistogramPointData pt) {
    Map<String, String> metricLabels = new HashMap<>();
    Map<String, String> resourceLabels = new HashMap<>();
    if (!splitAttributes(pt.getAttributes(), metricLabels, resourceLabels)) {
      return null;
    }

    long count = pt.getCount();
    double mean = count > 0 ? pt.getSum() / (double) count : 0.0;
    Distribution distribution =
        Distribution.newBuilder()
            .setCount(count)
            .setMean(mean)
            .addAllBucketCounts(pt.getCounts())
            .setBucketOptions(
                Distribution.BucketOptions.newBuilder()
                    .setExplicitBuckets(
                        Distribution.BucketOptions.Explicit.newBuilder()
                            .addAllBounds(pt.getBoundaries())
                            .build())
                    .build())
            .build();
    TimeInterval interval = cumulativeInterval(pt.getStartEpochNanos(), pt.getEpochNanos());
    Point point =
        Point.newBuilder()
            .setInterval(interval)
            .setValue(TypedValue.newBuilder().setDistributionValue(distribution).build())
            .build();
    return TimeSeries.newBuilder()
        .setMetric(Metric.newBuilder().setType(metricType).putAllLabels(metricLabels).build())
        .setResource(
            MonitoredResource.newBuilder()
                .setType(TelemetryConstants.MONITORED_RESOURCE)
                .putAllLabels(resourceLabels)
                .build())
        .setMetricKind(MetricDescriptor.MetricKind.CUMULATIVE)
        .setUnit(unit)
        .addPoints(point)
        .build();
  }

  private static boolean splitAttributes(
      Attributes attributes, Map<String, String> metricLabels, Map<String, String> resourceLabels) {
    boolean[] overflow = new boolean[] {false};
    attributes.forEach(
        (AttributeKey<?> key, Object value) -> {
          String k = key.getKey();
          if (TelemetryConstants.OTEL_METRIC_OVERFLOW_KEY.equals(k)) {
            overflow[0] = true;
            return;
          }
          String v = value == null ? "" : String.valueOf(value);
          if (TelemetryConstants.RESOURCE_LABEL_KEYS.contains(k)) {
            resourceLabels.put(k, v);
          } else if (TelemetryConstants.METRIC_LABEL_KEYS.contains(k)) {
            metricLabels.put(k, v);
          }
        });
    if (overflow[0]) {
      return false;
    }
    String resourceId = resourceLabels.get(TelemetryConstants.RESOURCE_ID);
    return resourceId != null && !resourceId.isEmpty();
  }

  private static TimeInterval cumulativeInterval(long startEpochNanos, long endEpochNanos) {
    long effectiveEnd = endEpochNanos;
    if (startEpochNanos / 1_000_000L >= effectiveEnd / 1_000_000L) {
      effectiveEnd = startEpochNanos + 1_000_000L;
    }
    return TimeInterval.newBuilder()
        .setStartTime(toTimestamp(startEpochNanos))
        .setEndTime(toTimestamp(effectiveEnd))
        .build();
  }

  private static Timestamp toTimestamp(long epochNanos) {
    long seconds = epochNanos / 1_000_000_000L;
    int nanos = (int) (epochNanos % 1_000_000_000L);
    if (nanos < 0) {
      seconds -= 1L;
      nanos += 1_000_000_000;
    }
    return Timestamp.newBuilder().setSeconds(seconds).setNanos(nanos).build();
  }

  @Override
  public CompletableResultCode flush() {
    return CompletableResultCode.ofSuccess();
  }

  @Override
  public CompletableResultCode shutdown() {
    // Shared MetricServiceClient is closed by TelemetryManager.
    return CompletableResultCode.ofSuccess();
  }

  @Override
  public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
    return AggregationTemporality.CUMULATIVE;
  }
}
