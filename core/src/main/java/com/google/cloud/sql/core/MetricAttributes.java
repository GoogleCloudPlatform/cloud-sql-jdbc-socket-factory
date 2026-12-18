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

import com.google.cloud.sql.AuthType;
import com.google.cloud.sql.IpType;
import java.util.Objects;

/** Immutable per-attempt metadata attached to built-in Cloud SQL metrics. */
final class MetricAttributes {
  private final AuthType authType;
  private final IpType ipType;
  private final String dialStatus;
  private final String connectionPart;
  private final String attemptStatus;

  private MetricAttributes(
      AuthType authType,
      IpType ipType,
      String dialStatus,
      String connectionPart,
      String attemptStatus) {
    this.authType = authType;
    this.ipType = ipType;
    this.dialStatus = dialStatus;
    this.connectionPart = connectionPart;
    this.attemptStatus = attemptStatus;
  }

  static MetricAttributes success(AuthType authType, IpType ipType) {
    return new MetricAttributes(
        authType,
        ipType,
        TelemetryConstants.CONNECT_SUCCESS,
        "",
        TelemetryConstants.CONNECT_SUCCESS);
  }

  static MetricAttributes failure(
      AuthType authType, IpType ipType, String connectionPart, String attemptStatus) {
    return new MetricAttributes(
        authType,
        ipType,
        TelemetryConstants.CONNECT_ERROR,
        connectionPart == null ? TelemetryConstants.UNKNOWN_VALUE : connectionPart,
        attemptStatus == null ? TelemetryConstants.STATUS_UNKNOWN_ERROR : attemptStatus);
  }

  AuthType getAuthType() {
    return authType;
  }

  IpType getIpType() {
    return ipType;
  }

  String getDialStatus() {
    return dialStatus;
  }

  String getConnectionPart() {
    return connectionPart;
  }

  String getAttemptStatus() {
    return attemptStatus;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof MetricAttributes)) {
      return false;
    }
    MetricAttributes that = (MetricAttributes) o;
    return authType == that.authType
        && ipType == that.ipType
        && Objects.equals(dialStatus, that.dialStatus)
        && Objects.equals(connectionPart, that.connectionPart)
        && Objects.equals(attemptStatus, that.attemptStatus);
  }

  @Override
  public int hashCode() {
    return Objects.hash(authType, ipType, dialStatus, connectionPart, attemptStatus);
  }
}
