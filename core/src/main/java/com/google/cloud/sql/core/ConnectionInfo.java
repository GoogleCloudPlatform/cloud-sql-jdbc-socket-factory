/*
 * Copyright 2023 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.cloud.sql.core;

import com.google.cloud.sql.ConnectorConfig;
import com.google.cloud.sql.IpType;
import com.google.cloud.sql.SecurityProviderLibrary;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;

/** Represents the results of a certificate and metadata refresh operation. */
class ConnectionInfo {

  private final InstanceMetadata instanceMetadata;
  private final SSLContext sslContext;
  private final SslData sslData;
  private final Instant expiration;

  ConnectionInfo(InstanceMetadata instanceMetadata, SslData sslData, Instant expiration) {
    this.instanceMetadata = instanceMetadata;
    this.sslData = sslData;
    this.sslContext = sslData.getSslContext();
    this.expiration = expiration;
  }

  public Instant getExpiration() {
    return expiration;
  }

  SSLContext getSslContext() {
    return sslContext;
  }

  Map<IpType, List<String>> getIpAddrs() {
    return instanceMetadata.getIpAddrs();
  }

  String getDatabaseVersion() {
    return instanceMetadata.getDatabaseVersion();
  }

  boolean isPostgres() {
    String dbVersion = getDatabaseVersion();
    return dbVersion != null && dbVersion.startsWith("POSTGRES");
  }

  SslData getSslData() {
    return sslData;
  }

  private static final class ResolvedIps {
    final List<String> ips;
    final IpType resolvedType;

    ResolvedIps(List<String> ips, IpType resolvedType) {
      this.ips = ips;
      this.resolvedType = resolvedType;
    }
  }

  private ResolvedIps resolvePreferredIps(List<IpType> ipTypes) {
    if (ipTypes == null || ipTypes.isEmpty()) {
      return new ResolvedIps(Collections.emptyList(), null);
    }
    for (IpType ipType : ipTypes) {
      if (ipType == IpType.SQL_DATA) {
        List<String> preferredIps = getIpAddrs().get(IpType.PRIVATE);
        if (preferredIps != null && !preferredIps.isEmpty()) {
          return new ResolvedIps(preferredIps, IpType.PRIVATE);
        }
        preferredIps = getIpAddrs().get(IpType.PSC);
        if (preferredIps != null && !preferredIps.isEmpty()) {
          return new ResolvedIps(preferredIps, IpType.PSC);
        }
        preferredIps = getIpAddrs().get(IpType.PUBLIC);
        if (preferredIps != null && !preferredIps.isEmpty()) {
          return new ResolvedIps(preferredIps, IpType.PUBLIC);
        }
      } else {
        List<String> preferredIps = getIpAddrs().get(ipType);
        if (preferredIps != null && !preferredIps.isEmpty()) {
          return new ResolvedIps(preferredIps, ipType);
        }
      }
    }
    return new ResolvedIps(Collections.emptyList(), null);
  }

  List<String> getPreferredIps(List<IpType> ipTypes) {
    return resolvePreferredIps(ipTypes).ips;
  }

  ConnectionMetadata toConnectionMetadata(
      ConnectionConfig config, CloudSqlInstanceName instanceName) {
    ResolvedIps resolved = resolvePreferredIps(config.getIpTypes());
    List<String> preferredIps = resolved.ips;
    if (preferredIps.isEmpty()) {
      throw new IllegalArgumentException(
          String.format(
              "[%s] Cloud SQL instance  does not have any IP addresses matching preferences (%s)",
              instanceName.getConnectionName(),
              config.getIpTypes().stream().map(IpType::toString).collect(Collectors.joining(","))));
    }

    SecurityProviderLibrary securityProviderLibrary =
        sslData.getSecurityProviderLibrary() != null
            ? sslData.getSecurityProviderLibrary()
            : (config.getConnectorConfig() != null
                ? config.getConnectorConfig().getSecurityProviderLibrary()
                : ConnectorConfig.DEFAULT_SECURITY_PROVIDER_LIBRARY);

    return new ConnectionMetadata(
        preferredIps,
        instanceMetadata.getIpAddrs(),
        sslData.getKeyManagerFactory(),
        sslData.getTrustManagerFactory(),
        sslData.getSslContext(),
        instanceMetadata.getMdxProtocolSupport(),
        instanceMetadata.getDatabaseVersion(),
        securityProviderLibrary,
        sslData.isSslContextSupportsPqc(),
        resolved.resolvedType,
        instanceName);
  }
}
