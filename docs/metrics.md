# Built-in Client-Side Metrics

The Cloud SQL Java Connector automatically exports lightweight client-side
connection metrics to Cloud Monitoring for both JDBC and R2DBC connections.
Metrics export is strictly fail-open: initialization, permission, quota, or
network errors never affect database connections.

## Default-On Behavior and Universe Gating

Built-in metrics are **enabled by default** when connecting to the default
Google Cloud universe (`googleapis.com`) using the standard Cloud SQL API
endpoints.

To prevent cross-universe credential or telemetry leakage, built-in metrics are
automatically disabled when:

- A non-default universe domain is configured (`cloudSqlUniverseDomain` /
  `UNIVERSE_DOMAIN` or `GOOGLE_CLOUD_UNIVERSE_DOMAIN`) unless explicitly
  enabled with `cloudSqlEnableBuiltInMetrics=true` /
  `ENABLE_BUILTIN_METRICS=true`.
- A custom non-`googleapis.com` `cloudSqlAdminRootUrl` (`ADMIN_ROOT_URL`) or
  `cloudSqlSqlDataEndpoint` (`withSqlDataEndpoint`) is paired with the default
  `googleapis.com` universe. In this combination, built-in metrics are always
  disabled — even when `cloudSqlEnableBuiltInMetrics=true` — to prevent sending
  tokens or telemetry to the public `googleapis.com` Monitoring API.
- The credential or Compute Engine metadata universe domain does not match the
  configured connector universe domain.

## Configuration Options

| JDBC Property | R2DBC Option | `ConnectorConfig.Builder` | Default | Description |
| --- | --- | --- | --- | --- |
| `cloudSqlEnableBuiltInMetrics` | `ENABLE_BUILTIN_METRICS` | `withEnableBuiltInMetrics(Boolean)` | `true` in default universe; `false` otherwise | Explicitly enable or disable built-in client-side metrics. |
| `cloudSqlApplicationName` | `APPLICATION_NAME` | `withApplicationName(String)` | `""` | Optional application label attached to the `application_name` monitored resource label. |
| `cloudSqlComputePlatform` | `COMPUTE_PLATFORM` | `withComputePlatform(ComputePlatform)` | Auto-detected | Optional override for the `compute_platform` resource label (`gce`, `gke`, `cloud_run`, `app_engine`, `cloud_functions`, `ai_studio`). |
| `cloudSqlAdminQuotaProject` | `ADMIN_QUOTA_PROJECT` | `withAdminQuotaProject(String)` | Unset | Optional quota/billing project sent as `x-goog-user-project` on Cloud SQL Admin API and Cloud Monitoring requests. |

### Opting Out

Set `cloudSqlEnableBuiltInMetrics=false` in JDBC connection properties:

```java
Properties connProps = new Properties();
connProps.setProperty("cloudSqlInstance", "project:region:instance");
connProps.setProperty("cloudSqlEnableBuiltInMetrics", "false");
```

Or on a named connector via `ConnectorConfig.Builder`:

```java
ConnectorConfig config =
    new ConnectorConfig.Builder()
        .withEnableBuiltInMetrics(false)
        .build();
ConnectorRegistry.register("my-connector", config);
```

Or in R2DBC via `ConnectionFactoryOptions`:

```java
ConnectionFactoryOptions options =
    ConnectionFactoryOptions.builder()
        .option(DRIVER, "gcp")
        .option(PROTOCOL, "postgresql")
        .option(HOST, "project:region:instance")
        .option(GcpConnectionFactoryProvider.ENABLE_BUILTIN_METRICS, false)
        .build();
```

## IAM Permissions, OAuth Scopes, and Quota Project

To export metrics, the credentials used by the connector require:

1. **IAM Role:** `roles/monitoring.metricWriter` on each target Cloud SQL
   instance's GCP project.
2. **OAuth Scope:** `https://www.googleapis.com/auth/monitoring.write` (or
   `https://www.googleapis.com/auth/cloud-platform`). For unscoped credentials,
   the connector automatically requests the `monitoring.write` scope.
3. **API Enablement & Quota Project:** The Cloud Monitoring API
   (`monitoring.googleapis.com`) must be enabled on the billed project. If your
   default credentials project does not have `monitoring.googleapis.com` enabled,
   set `cloudSqlAdminQuotaProject` (`ADMIN_QUOTA_PROJECT` /
   `withAdminQuotaProject(...)`) to a project where the Cloud Monitoring API is
   enabled.

If permissions, scopes, or API enablement are missing, the connector logs a
single-line remediation hint once per JVM and backs off exponentially without
impacting database traffic.

## Exported Metrics

Metrics are written every 60 seconds (with a bounded flush on connector
shutdown) to the `cloudsql.googleapis.com/InstanceClient` monitored resource:

- `cloudsql.googleapis.com/client/connector/open_connection_count` — Cumulative
  count of connection attempts by auth type, IP type, connection part, and
  classified status.
- `cloudsql.googleapis.com/client/connector/connect_latencies` — Distribution of
  connection establishment latencies (`ms`).
- `cloudsql.googleapis.com/client/connector/open_connections` — Gauge of
  currently open connections.
- `cloudsql.googleapis.com/client/connector/closed_connection_count` — Cumulative
  count of closed connections.
- `cloudsql.googleapis.com/client/connector/connection_durations` — Distribution
  of connection lifetimes (`s`).

> **JDBC vs. R2DBC measurement boundary:** For JDBC, `open_connection_count` and
> `connect_latencies` measure the connector's mTLS/socket dial before the
> database driver performs SQL login. For R2DBC, `open_connection_count` and
> `connect_latencies` are recorded when the underlying R2DBC driver emits a
> connection (or errors), so latency includes database login time and database
> login errors (such as wrong credentials) are also counted.
