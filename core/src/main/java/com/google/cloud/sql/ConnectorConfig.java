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

package com.google.cloud.sql;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.common.base.Objects;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * ConnectorConfig is an immutable configuration value object that holds the entire configuration of
 * a Cloud SQL Connector that may be used to connect to multiple Cloud SQL Instances.
 */
public class ConnectorConfig {
  public static final Duration DEFAULT_FAILOVER_PERIOD = Duration.ofSeconds(30);
  public static final Duration DEFAULT_RESOURCE_EXHAUSTED_COOLDOWN_PERIOD = Duration.ofSeconds(5);
  public static final SecurityProviderLibrary DEFAULT_SECURITY_PROVIDER_LIBRARY =
      SecurityProviderLibrary.JDK;

  // go into ConnectorConfig
  private final String targetPrincipal;
  private final List<String> delegates;
  private final String adminRootUrl;
  private final String adminServicePath;
  private final Supplier<GoogleCredentials> googleCredentialsSupplier;
  private final Function<String, String> instanceNameResolver;
  private final GoogleCredentials googleCredentials;
  private final String googleCredentialsPath;
  private final String adminQuotaProject;
  private final String universeDomain;

  private final RefreshStrategy refreshStrategy;

  /**
   * FailoverPeriod is the frequency with which the dialer will check if the DNS record has changed
   * for connections configured using a DNS name.
   */
  private final Duration failoverPeriod;

  private final String sqlDataEndpoint;
  private final Duration sqlDataStreamTimeout;
  private final Duration resourceExhaustedCooldownPeriod;
  private final SecurityProviderLibrary securityProviderLibrary;
  private final Boolean enableBuiltInMetrics;
  private final String applicationName;
  private final ComputePlatform computePlatform;

  private ConnectorConfig(
      String targetPrincipal,
      List<String> delegates,
      String adminRootUrl,
      String adminServicePath,
      Supplier<GoogleCredentials> googleCredentialsSupplier,
      GoogleCredentials googleCredentials,
      String googleCredentialsPath,
      String adminQuotaProject,
      String universeDomain,
      RefreshStrategy refreshStrategy,
      Function<String, String> instanceNameResolver,
      Duration failoverPeriod,
      String sqlDataEndpoint,
      Duration sqlDataStreamTimeout,
      Duration resourceExhaustedCooldownPeriod,
      SecurityProviderLibrary securityProviderLibrary,
      Boolean enableBuiltInMetrics,
      String applicationName,
      ComputePlatform computePlatform) {
    this.targetPrincipal = targetPrincipal;
    this.delegates = delegates;
    this.adminRootUrl = adminRootUrl;
    this.adminServicePath = adminServicePath;
    this.googleCredentialsSupplier = googleCredentialsSupplier;
    this.googleCredentials = googleCredentials;
    this.googleCredentialsPath = googleCredentialsPath;
    this.adminQuotaProject = adminQuotaProject;
    this.universeDomain = universeDomain;
    this.refreshStrategy = refreshStrategy;
    this.instanceNameResolver = instanceNameResolver;
    this.failoverPeriod = failoverPeriod;
    this.sqlDataEndpoint = sqlDataEndpoint;
    this.sqlDataStreamTimeout = sqlDataStreamTimeout;
    this.resourceExhaustedCooldownPeriod = resourceExhaustedCooldownPeriod;
    this.securityProviderLibrary = securityProviderLibrary;
    this.enableBuiltInMetrics = enableBuiltInMetrics;
    this.applicationName = applicationName;
    this.computePlatform = computePlatform;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof ConnectorConfig)) {
      return false;
    }
    ConnectorConfig that = (ConnectorConfig) o;
    return Objects.equal(targetPrincipal, that.targetPrincipal)
        && Objects.equal(delegates, that.delegates)
        && Objects.equal(adminRootUrl, that.adminRootUrl)
        && Objects.equal(adminServicePath, that.adminServicePath)
        && Objects.equal(googleCredentialsSupplier, that.googleCredentialsSupplier)
        && Objects.equal(googleCredentials, that.googleCredentials)
        && Objects.equal(googleCredentialsPath, that.googleCredentialsPath)
        && Objects.equal(adminQuotaProject, that.adminQuotaProject)
        && Objects.equal(universeDomain, that.universeDomain)
        && Objects.equal(refreshStrategy, that.refreshStrategy)
        && Objects.equal(instanceNameResolver, that.instanceNameResolver)
        && Objects.equal(failoverPeriod, that.failoverPeriod)
        && Objects.equal(sqlDataEndpoint, that.sqlDataEndpoint)
        && Objects.equal(sqlDataStreamTimeout, that.sqlDataStreamTimeout)
        && Objects.equal(resourceExhaustedCooldownPeriod, that.resourceExhaustedCooldownPeriod)
        && Objects.equal(securityProviderLibrary, that.securityProviderLibrary)
        && Objects.equal(enableBuiltInMetrics, that.enableBuiltInMetrics)
        && Objects.equal(applicationName, that.applicationName)
        && Objects.equal(computePlatform, that.computePlatform);
  }

  @Override
  public int hashCode() {
    return Objects.hashCode(
        targetPrincipal,
        delegates,
        adminRootUrl,
        adminServicePath,
        googleCredentialsSupplier,
        googleCredentials,
        googleCredentialsPath,
        adminQuotaProject,
        universeDomain,
        refreshStrategy,
        instanceNameResolver,
        failoverPeriod,
        sqlDataEndpoint,
        sqlDataStreamTimeout,
        resourceExhaustedCooldownPeriod,
        securityProviderLibrary,
        enableBuiltInMetrics,
        applicationName,
        computePlatform);
  }

  public String getTargetPrincipal() {
    return targetPrincipal;
  }

  public List<String> getDelegates() {
    return delegates;
  }

  public String getAdminRootUrl() {
    return adminRootUrl;
  }

  public String getAdminServicePath() {
    return adminServicePath;
  }

  public Supplier<GoogleCredentials> getGoogleCredentialsSupplier() {
    return googleCredentialsSupplier;
  }

  public GoogleCredentials getGoogleCredentials() {
    return googleCredentials;
  }

  public String getGoogleCredentialsPath() {
    return googleCredentialsPath;
  }

  public String getAdminQuotaProject() {
    return adminQuotaProject;
  }

  public String getUniverseDomain() {
    return universeDomain;
  }

  public RefreshStrategy getRefreshStrategy() {
    return refreshStrategy;
  }

  public Function<String, String> getInstanceNameResolver() {
    return instanceNameResolver;
  }

  public Duration getFailoverPeriod() {
    return failoverPeriod;
  }

  public String getSqlDataEndpoint() {
    return sqlDataEndpoint;
  }

  public Duration getSqlDataStreamTimeout() {
    return sqlDataStreamTimeout;
  }

  public Duration getResourceExhaustedCooldownPeriod() {
    return resourceExhaustedCooldownPeriod;
  }

  /**
   * Returns the JSSE provider library selection the connector uses for TLS connections to Cloud SQL
   * instances. Defaults to {@link SecurityProviderLibrary#JDK}.
   */
  public SecurityProviderLibrary getSecurityProviderLibrary() {
    return securityProviderLibrary;
  }

  /**
   * Returns whether built-in client metrics export is explicitly enabled or disabled, or {@code
   * null} when unset (in which case metrics default to enabled in the {@code googleapis.com}
   * universe and disabled in non-default universes). Pairing a custom non-{@code googleapis.com}
   * admin or SQL Data endpoint with the {@code googleapis.com} universe always disables built-in
   * metrics, even when explicitly set to {@code true}.
   */
  public Boolean getEnableBuiltInMetrics() {
    return enableBuiltInMetrics;
  }

  /**
   * Returns the user-declared {@code application_name} label for built-in client metrics, or {@code
   * null} when unset.
   */
  public String getApplicationName() {
    return applicationName;
  }

  /**
   * Returns the explicit {@link ComputePlatform} override for the {@code compute_platform} label of
   * built-in client metrics, or {@code null} to auto-detect.
   */
  public ComputePlatform getComputePlatform() {
    return computePlatform;
  }

  /** The builder for the ConnectionConfig. */
  public static class Builder {

    private String targetPrincipal;
    private List<String> delegates;
    private String adminRootUrl;
    private String adminServicePath;
    private Supplier<GoogleCredentials> googleCredentialsSupplier;
    private GoogleCredentials googleCredentials;
    private String googleCredentialsPath;
    private String adminQuotaProject;
    private String universeDomain;
    private RefreshStrategy refreshStrategy = RefreshStrategy.BACKGROUND;
    private Function<String, String> instanceNameResolver;

    private static final String DEFAULT_UNIVERSE_DOMAIN = "googleapis.com";
    private static final String UNIVERSE_DOMAIN_ENV_VAR = "GOOGLE_CLOUD_UNIVERSE_DOMAIN";

    private Duration failoverPeriod = DEFAULT_FAILOVER_PERIOD;
    private String sqlDataEndpoint;
    private Duration sqlDataStreamTimeout = Duration.ofHours(2);
    private Duration resourceExhaustedCooldownPeriod = DEFAULT_RESOURCE_EXHAUSTED_COOLDOWN_PERIOD;
    private SecurityProviderLibrary securityProviderLibrary = DEFAULT_SECURITY_PROVIDER_LIBRARY;
    private Boolean enableBuiltInMetrics;
    private String applicationName;
    private ComputePlatform computePlatform;

    /** Chained setter for TargetPrinciple field. */
    public Builder withTargetPrincipal(String targetPrincipal) {
      this.targetPrincipal = targetPrincipal;
      return this;
    }

    /** Chained setter for GoogleCredentialsSupplier field. */
    public Builder withGoogleCredentialsSupplier(
        Supplier<GoogleCredentials> googleCredentialsSupplier) {
      this.googleCredentialsSupplier = googleCredentialsSupplier;
      return this;
    }

    /** Chained setter for GoogleCredentials field. */
    public Builder withGoogleCredentials(GoogleCredentials googleCredentials) {
      this.googleCredentials = googleCredentials;
      return this;
    }

    /** Chained setter for GoogleCredentialsPath field. */
    public Builder withGoogleCredentialsPath(String googleCredentialsPath) {
      this.googleCredentialsPath = googleCredentialsPath;
      return this;
    }

    /** Chained setter for Delegates field. */
    public Builder withDelegates(List<String> delegates) {
      this.delegates = delegates;
      return this;
    }

    /** Chained setter for AdminRootUrl field. */
    public Builder withAdminRootUrl(String adminRootUrl) {
      this.adminRootUrl = adminRootUrl;
      return this;
    }

    /** Chained setter for AdminServicePath field. */
    public Builder withAdminServicePath(String adminServicePath) {
      this.adminServicePath = adminServicePath;
      return this;
    }

    /** Chained setter for AdminQuotaProject field. */
    public Builder withAdminQuotaProject(String adminQuotaProject) {
      this.adminQuotaProject = adminQuotaProject;
      return this;
    }

    /** Chained setter for UniverseDomain field. */
    public Builder withUniverseDomain(String universeDomain) {
      this.universeDomain = universeDomain;
      return this;
    }

    /** Chained setter for RefreshStrategy field. */
    public Builder withRefreshStrategy(RefreshStrategy refreshStrategy) {
      this.refreshStrategy = refreshStrategy;
      return this;
    }

    /** Chained setter for the InstanceNameResolver field. */
    public Builder withInstanceNameResolver(Function<String, String> instanceNameResolver) {
      this.instanceNameResolver = instanceNameResolver;
      return this;
    }

    /** Chained setter for the FailoverPeriod field. */
    public Builder withFailoverPeriod(Duration failoverPeriod) {
      this.failoverPeriod = failoverPeriod;
      return this;
    }

    /** Chained setter for the SqlDataEndpoint field. */
    public Builder withSqlDataEndpoint(String sqlDataEndpoint) {
      if (sqlDataEndpoint != null && !sqlDataEndpoint.trim().isEmpty()) {
        this.sqlDataEndpoint = sqlDataEndpoint.trim();
      }
      return this;
    }

    /** Chained setter for the SqlDataStreamTimeout field. */
    public Builder withSqlDataStreamTimeout(Duration sqlDataStreamTimeout) {
      if (sqlDataStreamTimeout != null) {
        this.sqlDataStreamTimeout = sqlDataStreamTimeout;
      }
      return this;
    }

    /** Chained setter for the ResourceExhaustedCooldownPeriod field. */
    public Builder withResourceExhaustedCooldownPeriod(Duration resourceExhaustedCooldownPeriod) {
      if (resourceExhaustedCooldownPeriod != null) {
        this.resourceExhaustedCooldownPeriod = resourceExhaustedCooldownPeriod;
      }
      return this;
    }

    /**
     * Sets the JSSE provider library used for TLS connections to Cloud SQL instances. A null value
     * resets it to the default, {@link SecurityProviderLibrary#JDK}.
     */
    public Builder withSecurityProviderLibrary(SecurityProviderLibrary securityProviderLibrary) {
      this.securityProviderLibrary =
          securityProviderLibrary == null
              ? DEFAULT_SECURITY_PROVIDER_LIBRARY
              : securityProviderLibrary;
      return this;
    }

    /** Enables or disables built-in client metrics export (null restores default behavior). */
    public Builder withEnableBuiltInMetrics(Boolean enableBuiltInMetrics) {
      this.enableBuiltInMetrics = enableBuiltInMetrics;
      return this;
    }

    /** Sets the {@code application_name} label reported in built-in client metrics. */
    public Builder withApplicationName(String applicationName) {
      this.applicationName = applicationName;
      return this;
    }

    /** Overrides the auto-detected {@code compute_platform} label in built-in client metrics. */
    public Builder withComputePlatform(ComputePlatform computePlatform) {
      this.computePlatform = computePlatform;
      return this;
    }

    /** Builds a new instance of {@code ConnectionConfig}. */
    public ConnectorConfig build() {
      // validate only one GoogleCredentials configuration field set
      int googleCredsCount = 0;
      if (googleCredentials != null) {
        googleCredsCount++;
      }
      if (googleCredentialsPath != null) {
        googleCredsCount++;
      }
      if (googleCredentialsSupplier != null) {
        googleCredsCount++;
      }
      if (googleCredsCount > 1) {
        throw new IllegalStateException(
            "Invalid configuration, more than one GoogleCredentials field has a value "
                + "(googleCredentials, googleCredentialsPath, googleCredentialsSupplier)");
      }
      if (adminRootUrl != null && universeDomain != null) {
        throw new IllegalStateException(
            "Can not set Admin API Endpoint and Universe Domain together, "
                + "set only Admin API Endpoint (it already contains the universe domain)");
      }

      String resolvedSqlDataEndpoint =
          resolveSqlDataEndpoint(sqlDataEndpoint, universeDomain, System::getenv);

      return new ConnectorConfig(
          targetPrincipal,
          delegates,
          adminRootUrl,
          adminServicePath,
          googleCredentialsSupplier,
          googleCredentials,
          googleCredentialsPath,
          adminQuotaProject,
          universeDomain,
          refreshStrategy,
          instanceNameResolver,
          failoverPeriod,
          resolvedSqlDataEndpoint,
          sqlDataStreamTimeout,
          resourceExhaustedCooldownPeriod,
          securityProviderLibrary,
          enableBuiltInMetrics,
          applicationName,
          computePlatform);
    }

    static String resolveSqlDataEndpoint(
        String sqlDataEndpoint, String universeDomain, Function<String, String> envGetter) {
      if (sqlDataEndpoint != null) {
        return sqlDataEndpoint;
      }
      String effectiveUniverse = universeDomain;
      if (effectiveUniverse == null || effectiveUniverse.trim().isEmpty()) {
        effectiveUniverse = envGetter.apply(UNIVERSE_DOMAIN_ENV_VAR);
      }
      if (effectiveUniverse != null && !effectiveUniverse.trim().isEmpty()) {
        return "sqladmin." + effectiveUniverse.trim();
      }
      return "sqladmin." + DEFAULT_UNIVERSE_DOMAIN;
    }
  }
}
