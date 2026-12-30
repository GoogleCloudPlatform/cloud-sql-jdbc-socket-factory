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
import static org.junit.Assume.assumeTrue;

import com.google.cloud.monitoring.v3.MetricServiceClient;
import com.google.cloud.monitoring.v3.MetricServiceSettings;
import com.google.cloud.sql.ConnectorConfig;
import com.google.monitoring.v3.ListTimeSeriesRequest;
import com.google.monitoring.v3.ProjectName;
import com.google.monitoring.v3.TimeInterval;
import com.google.monitoring.v3.TimeSeries;
import com.google.protobuf.Timestamp;
import java.net.Socket;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Live integration test verifying that the Java connector writes all 5 built-in client-side metrics
 * to Cloud Monitoring under {@code cloudsql.googleapis.com/InstanceClient}.
 */
@RunWith(JUnit4.class)
public class MetricsIntegrationTests {
  private static final List<String> METRIC_NAMES =
      Arrays.asList(
          "open_connection_count",
          "connect_latencies",
          "open_connections",
          "closed_connection_count",
          "connection_durations");

  @Test
  public void testBuiltInMetricsExportToCloudMonitoring() throws Exception {
    String connName = System.getenv("POSTGRES_CONNECTION_NAME");
    if (connName == null || connName.isEmpty()) {
      connName = System.getenv("MYSQL_CONNECTION_NAME");
    }
    assumeTrue(
        "POSTGRES_CONNECTION_NAME or MYSQL_CONNECTION_NAME must be set",
        connName != null && !connName.isEmpty());

    CloudSqlInstanceName instanceName = new CloudSqlInstanceName(connName);
    String appName = "java-e2e-" + UUID.randomUUID().toString().substring(0, 8);
    Instant startTime = Instant.now().minusSeconds(60);

    ConnectorConfig cc =
        new ConnectorConfig.Builder()
            .withEnableBuiltInMetrics(true)
            .withApplicationName(appName)
            .withAdminQuotaProject(instanceName.getProjectId())
            .build();
    ConnectionConfig config =
        new ConnectionConfig.Builder()
            .withCloudSqlInstance(connName)
            .withConnectorConfig(cc)
            .build();

    InternalConnectorRegistry.resetInstance();
    try {
      Socket socket = InternalConnectorRegistry.getInstance().connect(config);
      Thread.sleep(250);
      socket.close();
    } finally {
      InternalConnectorRegistry.resetInstance();
    }

    MetricServiceSettings settings =
        MetricServiceSettings.newBuilder().setQuotaProjectId(instanceName.getProjectId()).build();
    Map<String, TimeSeries> seen = new HashMap<>();
    try (MetricServiceClient client = MetricServiceClient.create(settings)) {
      long deadlineNanos = System.nanoTime() + TimeUnit.MINUTES.toNanos(4);
      while (System.nanoTime() < deadlineNanos && seen.size() < METRIC_NAMES.size()) {
        Instant now = Instant.now().plusSeconds(60);
        TimeInterval interval =
            TimeInterval.newBuilder()
                .setStartTime(Timestamp.newBuilder().setSeconds(startTime.getEpochSecond()).build())
                .setEndTime(Timestamp.newBuilder().setSeconds(now.getEpochSecond()).build())
                .build();
        for (String name : METRIC_NAMES) {
          if (seen.containsKey(name)) {
            continue;
          }
          String filter =
              String.format(
                  "metric.type = \"%s/%s\" AND resource.type = \"%s\" AND"
                      + " resource.labels.application_name = \"%s\"",
                  TelemetryConstants.METRIC_PREFIX,
                  name,
                  TelemetryConstants.MONITORED_RESOURCE,
                  appName);
          ListTimeSeriesRequest req =
              ListTimeSeriesRequest.newBuilder()
                  .setName(ProjectName.of(instanceName.getProjectId()).toString())
                  .setFilter(filter)
                  .setInterval(interval)
                  .setView(ListTimeSeriesRequest.TimeSeriesView.FULL)
                  .build();
          for (TimeSeries ts : client.listTimeSeries(req).iterateAll()) {
            seen.put(name, ts);
            break;
          }
        }
        if (seen.size() < METRIC_NAMES.size()) {
          Thread.sleep(5000);
        }
      }
    }

    assertThat(seen.keySet()).containsAtLeastElementsIn(METRIC_NAMES);
    TimeSeries openCount = seen.get("open_connection_count");
    assertThat(openCount.getResource().getLabelsMap()).containsEntry("connector_type", "java");
    assertThat(openCount.getResource().getLabelsMap()).containsEntry("application_name", appName);
    assertThat(openCount.getMetric().getLabelsMap()).containsEntry("status", "success");
  }
}
