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

import com.google.cloud.sql.IpType;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Represents the results of @link #fetchMetadata(). */
class InstanceMetadata {

  private final CloudSqlInstanceName instanceName;
  private final Map<IpType, List<String>> ipAddrs;
  private final List<Certificate> instanceCaCertificates;
  private final boolean casManagedCertificate;
  private final String dnsName;
  private final List<String> dnsNames;
  private final boolean pscEnabled;
  private final List<String> mdxProtocolSupport;
  private final String databaseVersion;

  InstanceMetadata(
      CloudSqlInstanceName instanceName,
      Map<IpType, List<String>> ipAddrs,
      List<Certificate> instanceCaCertificates,
      boolean casManagedCertificate,
      String dnsName,
      boolean pscEnabled,
      List<String> mdxProtocolSupport) {
    this(
        instanceName,
        ipAddrs,
        instanceCaCertificates,
        casManagedCertificate,
        dnsName,
        pscEnabled,
        mdxProtocolSupport,
        "");
  }

  InstanceMetadata(
      CloudSqlInstanceName instanceName,
      Map<IpType, List<String>> ipAddrs,
      List<Certificate> instanceCaCertificates,
      boolean casManagedCertificate,
      String dnsName,
      boolean pscEnabled,
      List<String> mdxProtocolSupport,
      String databaseVersion) {
    this(
        instanceName,
        ipAddrs,
        instanceCaCertificates,
        casManagedCertificate,
        dnsName,
        dnsName != null && !dnsName.isEmpty()
            ? Collections.singletonList(dnsName)
            : Collections.emptyList(),
        pscEnabled,
        mdxProtocolSupport,
        databaseVersion);
  }

  InstanceMetadata(
      CloudSqlInstanceName instanceName,
      Map<IpType, List<String>> ipAddrs,
      List<Certificate> instanceCaCertificates,
      boolean casManagedCertificate,
      String dnsName,
      List<String> dnsNames,
      boolean pscEnabled,
      List<String> mdxProtocolSupport,
      String databaseVersion) {
    this.instanceName = instanceName;
    this.ipAddrs = ipAddrs;
    this.instanceCaCertificates = instanceCaCertificates;
    this.casManagedCertificate = casManagedCertificate;
    this.dnsName = dnsName;
    this.dnsNames =
        dnsNames == null
            ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(dnsNames));
    this.pscEnabled = pscEnabled;
    this.mdxProtocolSupport = mdxProtocolSupport;
    this.databaseVersion = databaseVersion;
  }

  Map<IpType, List<String>> getIpAddrs() {
    return ipAddrs;
  }

  List<Certificate> getInstanceCaCertificates() {
    return instanceCaCertificates;
  }

  public boolean isCasManagedCertificate() {
    return casManagedCertificate;
  }

  public String getDnsName() {
    return dnsName;
  }

  public List<String> getDnsNames() {
    return dnsNames;
  }

  public boolean isPscEnabled() {
    return pscEnabled;
  }

  public CloudSqlInstanceName getInstanceName() {
    return instanceName;
  }

  public List<String> getMdxProtocolSupport() {
    return mdxProtocolSupport;
  }

  public String getDatabaseVersion() {
    return databaseVersion;
  }
}
