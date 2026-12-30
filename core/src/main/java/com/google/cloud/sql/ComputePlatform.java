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

package com.google.cloud.sql;

import java.util.Locale;

/**
 * Supported GCP compute platforms for the {@code compute_platform} label of built-in client
 * metrics. The set of values is closed to keep the cardinality of the {@code
 * cloudsql.googleapis.com/InstanceClient} monitored resource bounded.
 */
public enum ComputePlatform {
  GCE("gce"),
  GKE("gke"),
  CLOUD_RUN("cloud_run"),
  APP_ENGINE("app_engine"),
  CLOUD_FUNCTIONS("cloud_functions"),
  AI_STUDIO("ai_studio");

  private final String value;

  ComputePlatform(String value) {
    this.value = value;
  }

  /** Returns the lowercase snake_case label value for Cloud Monitoring. */
  public String getValue() {
    return value;
  }

  /**
   * Parses a compute platform name (case-insensitive, ignoring surrounding whitespace).
   *
   * @throws IllegalArgumentException if the value is not a recognized compute platform
   */
  public static ComputePlatform fromString(String value) {
    if (value == null || value.trim().isEmpty()) {
      throw new IllegalArgumentException("ComputePlatform value must not be null or empty.");
    }
    String normalized = value.trim().toLowerCase(Locale.ROOT);
    for (ComputePlatform platform : values()) {
      if (platform.value.equals(normalized)
          || platform.name().toLowerCase(Locale.ROOT).equals(normalized)) {
        return platform;
      }
    }
    StringBuilder valid = new StringBuilder();
    for (int i = 0; i < values().length; i++) {
      if (i > 0) {
        valid.append(", ");
      }
      valid.append(values()[i].value);
    }
    throw new IllegalArgumentException(
        String.format("Invalid computePlatform '%s'. Valid values are: %s.", value, valid));
  }
}
