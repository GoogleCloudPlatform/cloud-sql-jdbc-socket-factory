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

import com.google.api.client.auth.oauth2.TokenResponseException;
import com.google.api.client.googleapis.json.GoogleJsonError;
import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.client.http.HttpResponseException;
import com.google.api.gax.rpc.ApiException;
import com.google.api.gax.rpc.StatusCode;
import com.google.auth.oauth2.ComputeEngineCredentials;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ImpersonatedCredentials;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.cloud.sql.AuthType;
import com.google.cloud.sql.ComputePlatform;
import com.google.cloud.sql.IpType;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.naming.NamingException;

/** Constants, histogram buckets, environment detectors, and error classification for metrics. */
final class TelemetryConstants {
  private TelemetryConstants() {}

  static final String DEFAULT_UNIVERSE_DOMAIN = "googleapis.com";
  static final String MONITORING_WRITE_SCOPE = "https://www.googleapis.com/auth/monitoring.write";
  static final String CONNECTOR_TYPE_JAVA = "java";

  static final String METER_NAME = "cloudsql.googleapis.com/client/connector";
  static final String METRIC_PREFIX = "cloudsql.googleapis.com/client/connector";
  static final String MONITORED_RESOURCE = "cloudsql.googleapis.com/InstanceClient";

  static final String OPEN_CONNECTION_COUNT = "open_connection_count";
  static final String CONNECT_LATENCIES = "connect_latencies";
  static final String OPEN_CONNECTIONS = "open_connections";
  static final String CLOSED_CONNECTION_COUNT = "closed_connection_count";
  static final String CONNECTION_DURATIONS = "connection_durations";

  static final Set<String> EXPORTED_METRIC_TYPES =
      Collections.unmodifiableSet(
          new HashSet<>(
              Arrays.asList(
                  METRIC_PREFIX + "/" + OPEN_CONNECTION_COUNT,
                  METRIC_PREFIX + "/" + CONNECT_LATENCIES,
                  METRIC_PREFIX + "/" + OPEN_CONNECTIONS,
                  METRIC_PREFIX + "/" + CLOSED_CONNECTION_COUNT,
                  METRIC_PREFIX + "/" + CONNECTION_DURATIONS)));

  static final String UNIT_COUNT = "1";
  static final String UNIT_MS = "ms";
  static final String UNIT_SECONDS = "s";

  // MonitoredResource label keys.
  static final String RESOURCE_TYPE_KEY = "gcp.resource_type";
  static final String RESOURCE_CONTAINER = "resource_container";
  static final String RESOURCE_ID = "resource_id";
  static final String CLIENT_UID = "client_uid";
  static final String APPLICATION_NAME = "application_name";
  static final String REGION = "region";
  static final String CLIENT_REGION = "client_region";
  static final String COMPUTE_PLATFORM = "compute_platform";
  static final String CONNECTOR_TYPE = "connector_type";
  static final String CONNECTOR_VERSION = "connector_version";
  static final String DATABASE_ENGINE_TYPE = "database_engine_type";

  static final Set<String> RESOURCE_LABEL_KEYS =
      Collections.unmodifiableSet(
          new HashSet<>(
              Arrays.asList(
                  RESOURCE_CONTAINER,
                  RESOURCE_ID,
                  CLIENT_UID,
                  APPLICATION_NAME,
                  REGION,
                  CLIENT_REGION,
                  COMPUTE_PLATFORM,
                  CONNECTOR_TYPE,
                  CONNECTOR_VERSION,
                  DATABASE_ENGINE_TYPE)));

  // Metric label keys.
  static final String INSTANCE_AUTH_TYPE = "instance_auth_type";
  static final String INSTANCE_IP_TYPE = "instance_ip_type";
  static final String CONNECTION_PART = "connection_part";
  static final String STATUS = "status";

  static final Set<String> METRIC_LABEL_KEYS =
      Collections.unmodifiableSet(
          new HashSet<>(
              Arrays.asList(INSTANCE_AUTH_TYPE, INSTANCE_IP_TYPE, CONNECTION_PART, STATUS)));

  static final String OTEL_METRIC_OVERFLOW_KEY = "otel.metric.overflow";

  // Label values (lowercase snake_case).
  static final String UNKNOWN_VALUE = "unknown";
  static final String CONNECT_SUCCESS = "success";
  static final String CONNECT_ERROR = "error";

  static final String PART_CLIENT_TO_PROXY = "client_to_proxy";
  static final String PART_PROXY_TO_SERVER = "proxy_to_server";

  static final String STATUS_USER_ERROR = "user_error";
  static final String STATUS_AUTH_ERROR = "auth_error";
  static final String STATUS_REFRESH_FAILED_ERROR = "refresh_failed_error";
  static final String STATUS_DNS_LOOKUP_ERROR = "dns_lookup_error";
  static final String STATUS_RESOURCE_EXHAUSTED = "resource_exhausted";
  static final String STATUS_API_CALL_FAILED = "api_call_failed";
  static final String STATUS_UNKNOWN_ERROR = "unknown_error";

  static final String ENGINE_MYSQL = "mysql";
  static final String ENGINE_POSTGRESQL = "postgresql";
  static final String ENGINE_SQLSERVER = "sqlserver";

  static final long DEFAULT_EXPORT_INTERVAL_MS = TimeUnit.SECONDS.toMillis(60);
  static final long SHUTDOWN_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(5);
  static final long INIT_WAIT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(2);
  static final long EXPORT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(15);
  static final int METADATA_TIMEOUT_MS = 2000;
  static final long METADATA_TRANSIENT_FAILURE_TTL_MS = TimeUnit.SECONDS.toMillis(30);
  static final int MAX_METADATA_RESPONSE_BYTES = 4096;
  static final int MAX_BATCH_WRITE = 200;
  static final int MAX_INBOUND_METADATA_SIZE = 16 * 1024;
  static final int MAX_PROJECT_PROVIDERS = 32;
  static final int MAX_PENDING_RECORDERS = 32;
  static final int MAX_PENDING_HISTOGRAM_SAMPLES = 256;

  static final long PERMANENT_EXPORT_ERROR_INITIAL_BACKOFF_MS = TimeUnit.MINUTES.toMillis(10);
  static final long PERMANENT_EXPORT_ERROR_MAX_BACKOFF_MS = TimeUnit.HOURS.toMillis(1);
  static final long TRANSIENT_EXPORT_ERROR_INITIAL_BACKOFF_MS = TimeUnit.MINUTES.toMillis(2);
  static final long TRANSIENT_EXPORT_ERROR_MAX_BACKOFF_MS = TimeUnit.MINUTES.toMillis(16);
  static final double BACKOFF_JITTER = 0.2;

  static final String METADATA_BASE_URL = "http://169.254.169.254/computeMetadata/v1";
  static final String METADATA_ZONE_URL = METADATA_BASE_URL + "/instance/zone";
  static final String METADATA_EMAIL_URL =
      METADATA_BASE_URL + "/instance/service-accounts/default/email";
  static final String METADATA_UNIVERSE_URL = METADATA_BASE_URL + "/universe/universe-domain";

  private static final Pattern ZONE_PATH_PATTERN =
      Pattern.compile("^(?:projects/[a-z0-9-]+/zones/)?([a-z][a-z0-9-]{0,62})$");
  private static final Pattern CLIENT_REGION_PATTERN = Pattern.compile("^[a-z][a-z0-9-]{0,62}$");
  private static final Pattern ANSI_ESCAPE_PATTERN =
      Pattern.compile(
          "\u001B(?:\\[[0-9;?]*[ -/]*[@-~]|\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)|.)");
  private static final Pattern CONTROL_CHARS_PATTERN =
      Pattern.compile("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F-\\x9F\\u2028\\u2029]");
  private static final ConcurrentHashMap<String, CachedMetadata> METADATA_RESPONSE_CACHE =
      new ConcurrentHashMap<>();

  static final class MetadataResponse {
    final int statusCode;
    final String body;
    final boolean hasGoogleFlavor;

    MetadataResponse(int statusCode, String body, boolean hasGoogleFlavor) {
      this.statusCode = statusCode;
      this.body = body;
      this.hasGoogleFlavor = hasGoogleFlavor;
    }
  }

  private static final class CachedMetadata {
    final MetadataResponse response;
    final boolean permanent;
    final long expiresAtNanos;

    CachedMetadata(MetadataResponse response, boolean permanent, long expiresAtNanos) {
      this.response = response;
      this.permanent = permanent;
      this.expiresAtNanos = expiresAtNanos;
    }

    boolean isFresh(long nowNanos) {
      return permanent || (nowNanos - expiresAtNanos < 0L);
    }
  }

  private static final class MetadataWatchdog {
    static final ScheduledExecutorService EXECUTOR =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "cloud-sql-metadata-watchdog");
              t.setDaemon(true);
              return t;
            });
  }

  static void resetMetadataCacheForTests() {
    METADATA_RESPONSE_CACHE.clear();
  }

  static final List<Double> CONNECT_LATENCY_BUCKETS_MS = exponentialBuckets(1.0, 300_000.0, 20);
  static final List<Double> CONNECTION_DURATION_BUCKETS_S = exponentialBuckets(0.1, 86_400.0, 50);

  static List<Double> exponentialBuckets(double lo, double hi, int n) {
    if (lo <= 0 || hi <= lo || n < 2) {
      throw new IllegalArgumentException(
          String.format("Invalid bucket range lo=%s hi=%s n=%d", lo, hi, n));
    }
    double step = (Math.log(hi / lo) / Math.log(2.0)) / (n - 1);
    List<Double> buckets = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      buckets.add(lo * Math.pow(2.0, step * i));
    }
    buckets.set(0, lo);
    buckets.set(n - 1, hi);
    return Collections.unmodifiableList(buckets);
  }

  static boolean isDefaultUniverseEndpoint(String endpoint) {
    if (endpoint == null) {
      return true;
    }
    // Check raw string BEFORE trim() because String.trim() strips control chars <= 0x20 like \0.
    for (int i = 0; i < endpoint.length(); i++) {
      char ch = endpoint.charAt(i);
      if (ch < 0x20 || ch == 0x7F || ch == '\\') {
        return false;
      }
    }
    String trimmed = endpoint.trim();
    if (trimmed.isEmpty()) {
      return true;
    }
    if (trimmed.indexOf('@') >= 0 || trimmed.indexOf(' ') >= 0) {
      return false;
    }
    try {
      String normalized = trimmed.contains("://") ? trimmed : "https://" + trimmed;
      URI uri = new URI(normalized);
      if (!"https".equalsIgnoreCase(uri.getScheme())) {
        return false;
      }
      if (uri.getRawUserInfo() != null) {
        return false;
      }
      int port = uri.getPort();
      if (port != -1 && port != 443) {
        return false;
      }
      String host = uri.getHost();
      if (host == null || host.isEmpty()) {
        return false;
      }
      String lower = host.toLowerCase(Locale.ROOT);
      if (lower.endsWith(".")) {
        lower = lower.substring(0, lower.length() - 1);
      }
      if (lower.isEmpty() || lower.startsWith(".") || lower.contains("..")) {
        return false;
      }
      return lower.equals(DEFAULT_UNIVERSE_DOMAIN) || lower.endsWith("." + DEFAULT_UNIVERSE_DOMAIN);
    } catch (Exception e) {
      return false;
    }
  }

  static String authTypeValue(AuthType authType) {
    return authType == AuthType.IAM ? "iam" : "built_in";
  }

  static String ipTypeValue(IpType ipType) {
    if (ipType == null) {
      return UNKNOWN_VALUE;
    }
    switch (ipType) {
      case PUBLIC:
        return "public";
      case PRIVATE:
        return "private";
      case PSC:
        return "psc";
      case SQL_DATA:
        return "sql_data";
      default:
        return ipType.name().toLowerCase(Locale.ROOT);
    }
  }

  static String detectDatabaseEngineType(String dbVersion) {
    if (dbVersion == null || dbVersion.isEmpty()) {
      return UNKNOWN_VALUE;
    }
    if (dbVersion.startsWith("MYSQL")) {
      return ENGINE_MYSQL;
    }
    if (dbVersion.startsWith("POSTGRES")) {
      return ENGINE_POSTGRESQL;
    }
    if (dbVersion.startsWith("SQLSERVER")) {
      return ENGINE_SQLSERVER;
    }
    return UNKNOWN_VALUE;
  }

  static MetadataResponse queryMetadataResponse(String urlStr) {
    long nowNanos = System.nanoTime();
    CachedMetadata cached = METADATA_RESPONSE_CACHE.get(urlStr);
    if (cached != null && cached.isFresh(nowNanos)) {
      return cached.response;
    }
    // Perform HTTP probe outside ConcurrentHashMap lock so concurrent lookups are never blocked.
    MetadataResponse fetched = fetchMetadataUncached(urlStr);
    boolean permanent =
        fetched.hasGoogleFlavor && (fetched.statusCode == 200 || fetched.statusCode == 404);
    long expiresAt =
        permanent
            ? 0L
            : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(METADATA_TRANSIENT_FAILURE_TTL_MS);
    METADATA_RESPONSE_CACHE.put(urlStr, new CachedMetadata(fetched, permanent, expiresAt));
    return fetched;
  }

  private static MetadataResponse fetchMetadataUncached(String urlStr) {
    HttpURLConnection conn = null;
    ScheduledFuture<?> watchdog = null;
    long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(METADATA_TIMEOUT_MS);
    try {
      URL url = new URL(urlStr);
      final HttpURLConnection connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
      conn = connection;
      connection.setInstanceFollowRedirects(false);
      connection.setConnectTimeout(METADATA_TIMEOUT_MS);
      connection.setReadTimeout(METADATA_TIMEOUT_MS);
      connection.setRequestProperty("Metadata-Flavor", "Google");
      // OpenJDK HttpURLConnection ignores setReadTimeout() after stream open; enforce a true
      // wall-clock deadline across connect, headers, and body reads with a daemon watchdog.
      watchdog =
          MetadataWatchdog.EXECUTOR.schedule(
              () -> {
                try {
                  connection.disconnect();
                } catch (RuntimeException ignored) {
                  // Best-effort abort.
                }
              },
              METADATA_TIMEOUT_MS,
              TimeUnit.MILLISECONDS);
      int status = connection.getResponseCode();
      boolean googleFlavor = "Google".equals(connection.getHeaderField("Metadata-Flavor"));
      if (!googleFlavor) {
        return new MetadataResponse(-1, null, false);
      }
      if (status == 200) {
        try (InputStream in = connection.getInputStream()) {
          ByteArrayOutputStream out = new ByteArrayOutputStream();
          byte[] buf = new byte[512];
          int remaining = MAX_METADATA_RESPONSE_BYTES;
          while (remaining > 0) {
            if (deadlineNanos - System.nanoTime() <= 0L) {
              return new MetadataResponse(-1, null, false);
            }
            int n = in.read(buf, 0, Math.min(buf.length, remaining));
            if (n == -1) {
              break;
            }
            out.write(buf, 0, n);
            remaining -= n;
          }
          String body = new String(out.toByteArray(), StandardCharsets.UTF_8);
          int newline = body.indexOf('\n');
          if (newline >= 0) {
            body = body.substring(0, newline);
          }
          String trimmed = body.trim();
          return new MetadataResponse(status, trimmed.isEmpty() ? null : trimmed, true);
        }
      }
      return new MetadataResponse(status, null, true);
    } catch (Exception ignored) {
      // Off-GCP or metadata unreachable.
      return new MetadataResponse(-1, null, false);
    } finally {
      if (watchdog != null) {
        watchdog.cancel(false);
      }
      if (conn != null) {
        conn.disconnect();
      }
    }
  }

  static String queryMetadata(String urlStr) {
    MetadataResponse resp = queryMetadataResponse(urlStr);
    return resp.statusCode == 200 ? resp.body : null;
  }

  static String queryMetadataUniverseDomain(Function<String, String> metadataFetcherOverride) {
    if (metadataFetcherOverride != null) {
      String overridden = metadataFetcherOverride.apply(METADATA_UNIVERSE_URL);
      if (overridden == null) {
        return null;
      }
      String trimmed = overridden.trim().toLowerCase(Locale.ROOT);
      return trimmed.isEmpty() ? null : trimmed;
    }
    MetadataResponse resp = queryMetadataResponse(METADATA_UNIVERSE_URL);
    if (resp.statusCode == 200 && resp.body != null && !resp.body.isEmpty()) {
      return resp.body.trim().toLowerCase(Locale.ROOT);
    }
    if (resp.statusCode == 404 && resp.hasGoogleFlavor) {
      return DEFAULT_UNIVERSE_DOMAIN;
    }
    return null;
  }

  static String parseClientRegionFromZone(String zoneText) {
    if (zoneText == null) {
      return UNKNOWN_VALUE;
    }
    String trimmed = zoneText.trim().toLowerCase(Locale.ROOT);
    if (trimmed.isEmpty()) {
      return UNKNOWN_VALUE;
    }
    Matcher matcher = ZONE_PATH_PATTERN.matcher(trimmed);
    if (!matcher.matches()) {
      return UNKNOWN_VALUE;
    }
    String zone = matcher.group(1);
    int dash = zone.lastIndexOf('-');
    String candidate = dash > 0 ? zone.substring(0, dash) : zone;
    return CLIENT_REGION_PATTERN.matcher(candidate).matches() ? candidate : UNKNOWN_VALUE;
  }

  static String detectComputePlatform(Function<String, String> envGetter, boolean onGce) {
    if (isNonEmpty(envGetter.apply("KUBERNETES_SERVICE_HOST"))) {
      return ComputePlatform.GKE.getValue();
    }
    if (isNonEmpty(envGetter.apply("K_SERVICE"))) {
      return ComputePlatform.CLOUD_RUN.getValue();
    }
    if (isNonEmpty(envGetter.apply("GAE_SERVICE"))) {
      return ComputePlatform.APP_ENGINE.getValue();
    }
    if (isNonEmpty(envGetter.apply("FUNCTION_NAME"))) {
      return ComputePlatform.CLOUD_FUNCTIONS.getValue();
    }
    if (onGce) {
      return ComputePlatform.GCE.getValue();
    }
    return UNKNOWN_VALUE;
  }

  static String detectPrincipal(
      GoogleCredentials creds, Function<String, String> metadataFetcher, boolean onGce) {
    try {
      if (creds instanceof ServiceAccountCredentials) {
        String email = ((ServiceAccountCredentials) creds).getClientEmail();
        if (isNonEmpty(email)) {
          return email;
        }
      }
      if (creds instanceof ImpersonatedCredentials) {
        String account = ((ImpersonatedCredentials) creds).getAccount();
        if (isNonEmpty(account)) {
          return account;
        }
      }
      if (onGce && creds instanceof ComputeEngineCredentials && metadataFetcher != null) {
        String metaEmail = metadataFetcher.apply(METADATA_EMAIL_URL);
        if (isNonEmpty(metaEmail)) {
          return metaEmail;
        }
      }
    } catch (Exception ignored) {
      // Best effort only.
    }
    return "";
  }

  private static boolean isNonEmpty(String s) {
    return s != null && !s.isEmpty();
  }

  /** Classified (connection_part, status) pair for dial error telemetry. */
  static final class ClassifiedError {
    final String connectionPart;
    final String status;

    ClassifiedError(String connectionPart, String status) {
      this.connectionPart = connectionPart;
      this.status = status;
    }
  }

  /**
   * Classifies a dial error into {@code (connection_part, status)} by precedence: resource
   * exhaustion, gRPC/HTTP status, DNS lookup, token refresh, user error, refresh failure, or
   * unknown.
   */
  static ClassifiedError classifyDialError(Throwable err, boolean isRefresh) {
    if (err == null) {
      return new ClassifiedError("", CONNECT_SUCCESS);
    }
    List<Throwable> chain = collectChain(err);

    // 1. Explicit connector ResourceExhaustedException.
    for (Throwable t : chain) {
      if (t instanceof ResourceExhaustedException) {
        return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_RESOURCE_EXHAUSTED);
      }
    }

    // 2. gRPC / GAX status codes.
    Status.Code grpcCode = extractGrpcCode(chain);
    if (grpcCode != null) {
      switch (grpcCode) {
        case RESOURCE_EXHAUSTED:
          return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_RESOURCE_EXHAUSTED);
        case PERMISSION_DENIED:
        case UNAUTHENTICATED:
          return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_AUTH_ERROR);
        case INVALID_ARGUMENT:
        case NOT_FOUND:
        case ALREADY_EXISTS:
        case FAILED_PRECONDITION:
        case ABORTED:
        case OUT_OF_RANGE:
        case UNIMPLEMENTED:
        case INTERNAL:
        case UNAVAILABLE:
        case DATA_LOSS:
        case DEADLINE_EXCEEDED:
          return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_API_CALL_FAILED);
        default:
          break;
      }
    }

    // 3. Google HTTP API & OAuth token errors.
    for (Throwable t : chain) {
      if (t instanceof GoogleJsonResponseException) {
        GoogleJsonResponseException gjre = (GoogleJsonResponseException) t;
        if (gjre.getStatusCode() == 429 || isGoogleJsonRateLimit(gjre.getDetails())) {
          return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_RESOURCE_EXHAUSTED);
        }
        if (gjre.getStatusCode() == 401 || gjre.getStatusCode() == 403) {
          return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_AUTH_ERROR);
        }
      } else if (t instanceof TokenResponseException) {
        return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_AUTH_ERROR);
      } else if (t instanceof HttpResponseException) {
        int code = ((HttpResponseException) t).getStatusCode();
        if (code == 429) {
          return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_RESOURCE_EXHAUSTED);
        }
        if (code == 401 || code == 403) {
          return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_AUTH_ERROR);
        }
      }
    }

    // 4. DNS lookup errors (checked before IllegalArgumentException/IllegalStateException because
    //    DnsInstanceConnectionNameResolver wraps NameNotFoundException in
    // IllegalArgumentException).
    for (Throwable t : chain) {
      if (t instanceof UnknownHostException || t instanceof NamingException) {
        return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_DNS_LOOKUP_ERROR);
      }
    }

    // 5. Credential / IAM token-refresh errors (checked before IllegalStateException user errors
    //    because DefaultAccessTokenSupplier throws IllegalStateException on token failures).
    for (Throwable t : chain) {
      if (isTokenRefreshAuthError(t)) {
        return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_AUTH_ERROR);
      }
    }

    // 6. Config / validation errors.
    for (Throwable t : chain) {
      if (t instanceof IllegalArgumentException || t instanceof IllegalStateException) {
        return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_USER_ERROR);
      }
    }

    // 7. Refresh errors.
    if (isRefresh) {
      return new ClassifiedError(PART_CLIENT_TO_PROXY, STATUS_REFRESH_FAILED_ERROR);
    }

    return new ClassifiedError(UNKNOWN_VALUE, STATUS_UNKNOWN_ERROR);
  }

  private static boolean isTokenRefreshAuthError(Throwable t) {
    String className = t.getClass().getName();
    if ("com.google.auth.oauth2.OAuthException".equals(className)
        || "com.google.auth.oauth2.GoogleAuthException".equals(className)) {
      return true;
    }
    if (t instanceof IllegalStateException && t.getMessage() != null) {
      String msg = t.getMessage().toLowerCase(Locale.ROOT);
      return msg.contains("error refreshing credentials")
          || msg.contains("error refreshing downscoped credentials")
          || msg.contains("access token has length of zero")
          || msg.contains("downscoped access token has length of zero")
          || msg.contains("access token expiration time is in the past");
    }
    return false;
  }

  private static boolean isGoogleJsonRateLimit(GoogleJsonError details) {
    if (details == null || details.getErrors() == null) {
      return false;
    }
    for (GoogleJsonError.ErrorInfo info : details.getErrors()) {
      String reason = info.getReason();
      if ("rateLimitExceeded".equals(reason)
          || "userRateLimitExceeded".equals(reason)
          || "quotaExceeded".equals(reason)) {
        return true;
      }
    }
    return false;
  }

  static List<Throwable> collectChain(Throwable err) {
    List<Throwable> chain = new ArrayList<>();
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
    Throwable cur = err;
    while (cur != null && seen.add(cur)) {
      chain.add(cur);
      cur = cur.getCause();
    }
    return chain;
  }

  static Status.Code extractGrpcCode(List<Throwable> chain) {
    for (Throwable t : chain) {
      if (t instanceof StatusRuntimeException) {
        return ((StatusRuntimeException) t).getStatus().getCode();
      }
      if (t instanceof StatusException) {
        return ((StatusException) t).getStatus().getCode();
      }
      if (t instanceof ApiException) {
        StatusCode statusCode = ((ApiException) t).getStatusCode();
        StatusCode.Code gaxCode = statusCode != null ? statusCode.getCode() : null;
        if (gaxCode != null) {
          try {
            return Status.Code.valueOf(gaxCode.name());
          } catch (IllegalArgumentException ignored) {
            // Fall through if GAX code does not map 1:1.
          }
        }
      }
    }
    return null;
  }

  static String sanitizeForLog(String value) {
    if (value == null || value.isEmpty()) {
      return "";
    }
    String cleaned = ANSI_ESCAPE_PATTERN.matcher(value).replaceAll("");
    cleaned = CONTROL_CHARS_PATTERN.matcher(cleaned).replaceAll("");
    return cleaned.replaceAll("\\s+", " ").trim();
  }

  static String singleLine(Throwable t) {
    if (t == null) {
      return "";
    }
    String msg = t.getMessage();
    if (msg == null || msg.isEmpty()) {
      msg = t.toString();
    }
    return sanitizeForLog(msg);
  }
}
