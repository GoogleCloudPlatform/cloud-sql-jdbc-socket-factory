/*
 * Copyright 2023 Google LLC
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
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import java.security.KeyPair;
import java.util.List;

/** Internal Use Only: Gets the instance data for the CloudSqlInstance from the API. */
interface ConnectionInfoRepository {
  /** Internal Use Only: Gets the instance data for the CloudSqlInstance from the API. */
  ListenableFuture<ConnectionInfo> getConnectionInfo(
      CloudSqlInstanceName instanceName,
      AccessTokenSupplier accessTokenSupplier,
      AuthType authType,
      ListeningScheduledExecutorService executor,
      ListenableFuture<KeyPair> keyPair);

  ConnectionInfo getConnectionInfoSync(
      CloudSqlInstanceName instanceName,
      AccessTokenSupplier accessTokenSupplier,
      AuthType authType,
      KeyPair keyPair);

  String resolveConnectionName(String region, String dnsName);

  /**
   * Fetches the authoritative DNS names for {@code instanceName} from the Cloud SQL Admin API
   * without requiring IP addresses, server CA certificates, or ephemeral certificates.
   */
  default List<String> getAuthoritativeDnsNames(CloudSqlInstanceName instanceName) {
    throw new UnsupportedOperationException("getAuthoritativeDnsNames is not implemented");
  }
}
