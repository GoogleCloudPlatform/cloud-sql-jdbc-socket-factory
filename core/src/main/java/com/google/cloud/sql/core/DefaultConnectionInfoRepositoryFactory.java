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

import com.google.api.client.googleapis.services.CommonGoogleClientRequestInitializer;
import com.google.api.client.googleapis.services.GoogleClientRequestInitializer;
import com.google.api.client.http.HttpRequestInitializer;
import com.google.api.client.http.HttpTransport;
import com.google.api.client.json.JsonFactory;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.sqladmin.SQLAdmin;
import com.google.cloud.sql.ConnectorConfig;
import java.io.IOException;
import java.security.GeneralSecurityException;

/** Factory for creating a SQLAdmin client that interacts with the real SQL Admin API. */
public class DefaultConnectionInfoRepositoryFactory implements ConnectionInfoRepositoryFactory {
  private final String userAgents;

  /**
   * Initializes a new SQLAdminApiClientFactory class from defaults and provided userAgents.
   *
   * @param userAgents string representing userAgents for the admin API client
   */
  public DefaultConnectionInfoRepositoryFactory(String userAgents) {
    this.userAgents = userAgents;
  }

  @Override
  public DefaultConnectionInfoRepository create(
      HttpRequestInitializer requestInitializer, ConnectorConfig config) {
    SQLAdmin adminApiBuilder = getApiBuilder(requestInitializer, config);
    return new DefaultConnectionInfoRepository(
        adminApiBuilder, config.getSecurityProviderLibrary());
  }

  @Override
  public String getUserAgents() {
    return this.userAgents;
  }

  @SuppressWarnings("deprecation")
  private SQLAdmin getApiBuilder(
      HttpRequestInitializer requestInitializer, ConnectorConfig config) {
    HttpTransport httpTransport;
    try {
      httpTransport =
          com.google.api.client.googleapis.javanet.GoogleNetHttpTransport.newTrustedTransport();
    } catch (GeneralSecurityException | IOException err) {
      throw new RuntimeException("Unable to initialize HTTP transport", err);
    }
    return buildApiClient(httpTransport, requestInitializer, config);
  }

  /** Builds the SQLAdmin client using the provided HTTP transport. */
  SQLAdmin buildApiClient(
      HttpTransport httpTransport,
      HttpRequestInitializer requestInitializer,
      ConnectorConfig config) {
    JsonFactory jsonFactory = GsonFactory.getDefaultInstance();
    SQLAdmin.Builder adminApiBuilder =
        new SQLAdmin.Builder(httpTransport, jsonFactory, disableRedirects(requestInitializer))
            .setApplicationName(userAgents);
    if (config.getAdminRootUrl() != null) {
      adminApiBuilder.setRootUrl(config.getAdminRootUrl());
    }
    if (config.getAdminServicePath() != null) {
      adminApiBuilder.setServicePath(config.getAdminServicePath());
    }
    if (config.getAdminQuotaProject() != null) {
      GoogleClientRequestInitializer clientRequestInitializer =
          CommonGoogleClientRequestInitializer.newBuilder()
              .setUserProject(config.getAdminQuotaProject())
              .build();
      adminApiBuilder.setGoogleClientRequestInitializer(clientRequestInitializer);
    }
    if (config.getUniverseDomain() != null) {
      adminApiBuilder.setUniverseDomain(config.getUniverseDomain());
    }
    return adminApiBuilder.build();
  }

  /**
   * Wraps the request initializer so that SQL Admin API requests do not follow HTTP redirects. The
   * SQL Admin API does not use redirects, so a redirect response is surfaced as an error instead of
   * re-sending the request body and Authorization header to the redirect target.
   */
  static HttpRequestInitializer disableRedirects(HttpRequestInitializer delegate) {
    return request -> {
      if (delegate != null) {
        delegate.initialize(request);
      }
      request.setFollowRedirects(false);
    };
  }
}
