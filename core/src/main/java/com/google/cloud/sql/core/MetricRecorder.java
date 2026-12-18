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

/** Records built-in client-side metrics for a Cloud SQL instance. */
interface MetricRecorder {
  MetricRecorder withDatabaseEngine(String databaseEngineType);

  String getDatabaseEngine();

  void recordOpenConnection(MetricAttributes attrs);

  void recordClosedConnection(MetricAttributes attrs);

  void recordClosedConnectionCount(MetricAttributes attrs);

  void recordConnectLatencies(MetricAttributes attrs, double latencyMs);

  void recordConnectionDuration(MetricAttributes attrs, double durationSec);

  void recordOpenConnectionCount(MetricAttributes attrs);

  default void addOpenConnections(MetricAttributes attrs, long delta) {
    if (delta > 0L) {
      for (long i = 0; i < delta; i++) {
        recordOpenConnection(attrs);
      }
    } else if (delta < 0L) {
      for (long i = 0; i < -delta; i++) {
        recordClosedConnection(attrs);
      }
    }
  }

  default void addOpenConnectionCount(MetricAttributes attrs, long count) {
    for (long i = 0; i < count; i++) {
      recordOpenConnectionCount(attrs);
    }
  }

  default void addClosedConnectionCount(MetricAttributes attrs, long count) {
    for (long i = 0; i < count; i++) {
      recordClosedConnectionCount(attrs);
    }
  }
}
