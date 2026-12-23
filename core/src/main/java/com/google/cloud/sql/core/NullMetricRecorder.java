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

/** No-op {@link MetricRecorder} used when built-in metrics are disabled or unavailable. */
enum NullMetricRecorder implements MetricRecorder {
  INSTANCE;

  @Override
  public MetricRecorder withDatabaseEngine(String databaseEngineType) {
    return this;
  }

  @Override
  public String getDatabaseEngine() {
    return "";
  }

  @Override
  public void recordOpenConnection(MetricAttributes attrs) {}

  @Override
  public void recordClosedConnection(MetricAttributes attrs) {}

  @Override
  public void recordClosedConnectionCount(MetricAttributes attrs) {}

  @Override
  public void recordConnectLatencies(MetricAttributes attrs, double latencyMs) {}

  @Override
  public void recordConnectionDuration(MetricAttributes attrs, double durationSec) {}

  @Override
  public void recordOpenConnectionCount(MetricAttributes attrs) {}

  @Override
  public void addOpenConnections(MetricAttributes attrs, long delta) {}

  @Override
  public void addOpenConnectionCount(MetricAttributes attrs, long count) {}

  @Override
  public void addClosedConnectionCount(MetricAttributes attrs, long count) {}
}
