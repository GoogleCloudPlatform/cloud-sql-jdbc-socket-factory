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
import com.google.cloud.sql.ConnectorConfig;
import com.google.cloud.sql.IpType;
import com.google.cloud.sql.RefreshStrategy;
import com.google.cloud.sql.SecurityProviderLibrary;
import com.google.common.base.Splitter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * ConnectionConfig is an immutable configuration value object that holds the entire configuration
 * of a CloudSqlInstance connection.
 *
 * <p>WARNING: This is an internal class. The API is subject to change without notice.
 */
public class ConnectionConfig {

  public static final String CLOUD_SQL_INSTANCE_PROPERTY = "cloudSqlInstance";
  public static final String CLOUD_SQL_NAMED_CONNECTOR_PROPERTY = "cloudSqlNamedConnector";
  public static final String CLOUD_SQL_DELEGATES_PROPERTY = "cloudSqlDelegates";
  public static final String CLOUD_SQL_TARGET_PRINCIPAL_PROPERTY = "cloudSqlTargetPrincipal";
  public static final String CLOUD_SQL_ADMIN_ROOT_URL_PROPERTY = "cloudSqlAdminRootUrl";
  public static final String CLOUD_SQL_ADMIN_SERVICE_PATH_PROPERTY = "cloudSqlAdminServicePath";
  public static final String CLOUD_SQL_REFRESH_STRATEGY_PROPERTY = "cloudSqlRefreshStrategy";
  public static final String UNIX_SOCKET_PROPERTY = "unixSocketPath";
  public static final String UNIX_SOCKET_PATH_SUFFIX_PROPERTY = "cloudSqlUnixSocketPathSuffix";
  public static final String ENABLE_IAM_AUTH_PROPERTY = "enableIamAuth";
  public static final String IP_TYPES_PROPERTY = "ipTypes";
  public static final String CLOUD_SQL_ADMIN_QUOTA_PROJECT_PROPERTY = "cloudSqlAdminQuotaProject";
  public static final String CLOUD_SQL_UNIVERSE_DOMAIN = "cloudSqlUniverseDomain";
  public static final String CLOUD_SQL_TLS_PROVIDER_PROPERTY = "cloudSqlTlsProvider";
  public static final AuthType DEFAULT_AUTH_TYPE = AuthType.PASSWORD;
  public static final String DEFAULT_IP_TYPES = "PUBLIC,PRIVATE";
  public static final List<IpType> DEFAULT_IP_TYPE_LIST =
      Arrays.asList(IpType.PUBLIC, IpType.PRIVATE);
  public static final String CLOUD_SQL_GOOGLE_CREDENTIALS_PATH = "cloudSqlGoogleCredentialsPath";
  public static final String MDX_CLIENT_PROTOCOL_TYPE = "mdxClientProtocolType";
  public static final String CLOUD_SQL_SQL_DATA_ENDPOINT_PROPERTY = "cloudSqlSqlDataEndpoint";
  public static final String CLOUD_SQL_SQL_DATA_STREAM_TIMEOUT_PROPERTY =
      "cloudSqlSqlDataStreamTimeout";
  public static final String CLOUD_SQL_RESOURCE_EXHAUSTED_COOLDOWN_PERIOD_PROPERTY =
      "cloudSqlResourceExhaustedCooldownPeriod";

  private static final String DEFAULT_UNIVERSE_DOMAIN = "googleapis.com";
  private static final String UNIVERSE_DOMAIN_ENV_VAR = "GOOGLE_CLOUD_UNIVERSE_DOMAIN";
  private static final Pattern HOSTNAME_PATTERN =
      Pattern.compile("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$");

  private final ConnectorConfig connectorConfig;
  private final String cloudSqlInstance;
  private final String namedConnector;
  private final String unixSocketPath;
  private final List<IpType> ipTypes;

  private final AuthType authType;
  private final String unixSocketPathSuffix;
  private final String domainName;
  private final String mdxClientProtocolType;

  /** Create a new ConnectionConfig from the well known JDBC Connection properties. */
  public static ConnectionConfig fromConnectionProperties(Properties props) {
    // TODO convert internal uses to fromConnectionProperties(props, domainName)
    return fromConnectionProperties(props, null);
  }

  /**
   * Create a new ConnectionConfig from the well known JDBC Connection properties, also setting
   * database domain name.
   */
  public static ConnectionConfig fromConnectionProperties(Properties props, String domainName) {
    final String csqlInstanceName = props.getProperty(ConnectionConfig.CLOUD_SQL_INSTANCE_PROPERTY);
    final String namedConnection =
        props.getProperty(ConnectionConfig.CLOUD_SQL_NAMED_CONNECTOR_PROPERTY);

    final String unixSocketPath = props.getProperty(ConnectionConfig.UNIX_SOCKET_PROPERTY);
    final AuthType authType =
        Boolean.parseBoolean(props.getProperty(ConnectionConfig.ENABLE_IAM_AUTH_PROPERTY))
            ? AuthType.IAM
            : AuthType.PASSWORD;
    final String targetPrincipal =
        props.getProperty(ConnectionConfig.CLOUD_SQL_TARGET_PRINCIPAL_PROPERTY);
    final String delegatesStr = props.getProperty(ConnectionConfig.CLOUD_SQL_DELEGATES_PROPERTY);
    final List<String> delegates;
    if (delegatesStr != null && !delegatesStr.isEmpty()) {
      delegates = Arrays.asList(delegatesStr.split(","));
    } else {
      delegates = Collections.emptyList();
    }
    final List<IpType> ipTypes =
        listIpTypes(
            props.getProperty(
                ConnectionConfig.IP_TYPES_PROPERTY, ConnectionConfig.DEFAULT_IP_TYPES));
    final String adminRootUrl =
        props.getProperty(ConnectionConfig.CLOUD_SQL_ADMIN_ROOT_URL_PROPERTY);
    final String adminServicePath =
        props.getProperty(ConnectionConfig.CLOUD_SQL_ADMIN_SERVICE_PATH_PROPERTY);
    final String unixSocketPathSuffix =
        props.getProperty(ConnectionConfig.UNIX_SOCKET_PATH_SUFFIX_PROPERTY);
    final String googleCredentialsPath =
        props.getProperty(ConnectionConfig.CLOUD_SQL_GOOGLE_CREDENTIALS_PATH);
    final String adminQuotaProject =
        props.getProperty(ConnectionConfig.CLOUD_SQL_ADMIN_QUOTA_PROJECT_PROPERTY);
    final String universeDomain = props.getProperty(ConnectionConfig.CLOUD_SQL_UNIVERSE_DOMAIN);
    final String refreshStrategyStr =
        props.getProperty(ConnectionConfig.CLOUD_SQL_REFRESH_STRATEGY_PROPERTY);
    final RefreshStrategy refreshStrategy =
        "lazy".equalsIgnoreCase(refreshStrategyStr)
            ? RefreshStrategy.LAZY
            : RefreshStrategy.BACKGROUND;

    final String mdxClientProtocolType =
        props.getProperty(ConnectionConfig.MDX_CLIENT_PROTOCOL_TYPE);

    final String tlsProviderStr =
        props.getProperty(ConnectionConfig.CLOUD_SQL_TLS_PROVIDER_PROPERTY);
    SecurityProviderLibrary securityProviderLibrary =
        ConnectorConfig.DEFAULT_SECURITY_PROVIDER_LIBRARY;
    if (tlsProviderStr != null && !tlsProviderStr.trim().isEmpty()) {
      try {
        securityProviderLibrary = SecurityProviderLibrary.fromString(tlsProviderStr);
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            String.format(
                "Invalid value for %s: %s. Valid values are JDK, AUTO and CONSCRYPT.",
                ConnectionConfig.CLOUD_SQL_TLS_PROVIDER_PROPERTY, tlsProviderStr),
            e);
      }
    }

    final String sqlDataEndpoint =
        props.getProperty(ConnectionConfig.CLOUD_SQL_SQL_DATA_ENDPOINT_PROPERTY);
    validateSqlDataEndpoint(sqlDataEndpoint, universeDomain, System::getenv);
    final String sqlDataStreamTimeoutStr =
        props.getProperty(ConnectionConfig.CLOUD_SQL_SQL_DATA_STREAM_TIMEOUT_PROPERTY);
    Duration sqlDataStreamTimeout = null;
    if (sqlDataStreamTimeoutStr != null && !sqlDataStreamTimeoutStr.trim().isEmpty()) {
      try {
        sqlDataStreamTimeout = Duration.ofMillis(Long.parseLong(sqlDataStreamTimeoutStr.trim()));
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(
            String.format(
                "Invalid value for %s: %s",
                ConnectionConfig.CLOUD_SQL_SQL_DATA_STREAM_TIMEOUT_PROPERTY,
                sqlDataStreamTimeoutStr),
            e);
      }
    }

    final String cooldownPeriodStr =
        props.getProperty(ConnectionConfig.CLOUD_SQL_RESOURCE_EXHAUSTED_COOLDOWN_PERIOD_PROPERTY);
    Duration cooldownPeriod = null;
    if (cooldownPeriodStr != null && !cooldownPeriodStr.trim().isEmpty()) {
      try {
        cooldownPeriod = Duration.ofMillis(Long.parseLong(cooldownPeriodStr.trim()));
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(
            String.format(
                "Invalid value for %s: %s",
                ConnectionConfig.CLOUD_SQL_RESOURCE_EXHAUSTED_COOLDOWN_PERIOD_PROPERTY,
                cooldownPeriodStr),
            e);
      }
    }

    ConnectorConfig.Builder connectorConfigBuilder =
        new ConnectorConfig.Builder()
            .withTargetPrincipal(targetPrincipal)
            .withDelegates(delegates)
            .withAdminRootUrl(adminRootUrl)
            .withAdminServicePath(adminServicePath)
            .withGoogleCredentialsPath(googleCredentialsPath)
            .withAdminQuotaProject(adminQuotaProject)
            .withUniverseDomain(universeDomain)
            .withRefreshStrategy(refreshStrategy)
            .withSecurityProviderLibrary(securityProviderLibrary);

    if (sqlDataEndpoint != null) {
      connectorConfigBuilder.withSqlDataEndpoint(sqlDataEndpoint);
    }
    if (sqlDataStreamTimeout != null) {
      connectorConfigBuilder.withSqlDataStreamTimeout(sqlDataStreamTimeout);
    }
    if (cooldownPeriod != null) {
      connectorConfigBuilder.withResourceExhaustedCooldownPeriod(cooldownPeriod);
    }

    return new ConnectionConfig(
        csqlInstanceName,
        namedConnection,
        unixSocketPath,
        ipTypes,
        authType,
        unixSocketPathSuffix,
        domainName,
        connectorConfigBuilder.build(),
        mdxClientProtocolType);
  }

  /**
   * Validates the SQL Data API endpoint supplied through connection properties. The endpoint
   * receives the application's Google credentials, so it must be a host within the Google APIs
   * domain ({@code googleapis.com}) or within the configured universe domain. Endpoints configured
   * programmatically through {@link ConnectorConfig.Builder#withSqlDataEndpoint(String)} are not
   * restricted.
   *
   * @throws IllegalArgumentException if the endpoint is not an allowed host[:port] value.
   */
  static void validateSqlDataEndpoint(
      String sqlDataEndpoint, String universeDomain, Function<String, String> envGetter) {
    if (sqlDataEndpoint == null || sqlDataEndpoint.trim().isEmpty()) {
      return;
    }
    String endpoint = sqlDataEndpoint.trim();
    String host = endpoint;
    int colonIndex = endpoint.indexOf(':');
    if (colonIndex >= 0) {
      host = endpoint.substring(0, colonIndex);
      String portStr = endpoint.substring(colonIndex + 1);
      int port;
      try {
        port = Integer.parseInt(portStr);
      } catch (NumberFormatException e) {
        throw invalidSqlDataEndpoint(endpoint, "the port is not a valid number");
      }
      if (port < 1 || port > 65535) {
        throw invalidSqlDataEndpoint(endpoint, "the port is out of range");
      }
    }
    host = host.toLowerCase(Locale.ROOT);
    if (!HOSTNAME_PATTERN.matcher(host).matches()) {
      throw invalidSqlDataEndpoint(endpoint, "the value must be in the form host[:port]");
    }

    String effectiveUniverse = universeDomain;
    if (effectiveUniverse == null || effectiveUniverse.trim().isEmpty()) {
      effectiveUniverse = envGetter.apply(UNIVERSE_DOMAIN_ENV_VAR);
    }
    if (effectiveUniverse == null || effectiveUniverse.trim().isEmpty()) {
      effectiveUniverse = DEFAULT_UNIVERSE_DOMAIN;
    }
    effectiveUniverse = effectiveUniverse.trim().toLowerCase(Locale.ROOT);

    if (host.endsWith("." + DEFAULT_UNIVERSE_DOMAIN) || host.endsWith("." + effectiveUniverse)) {
      return;
    }
    throw invalidSqlDataEndpoint(
        endpoint,
        String.format(
            "the host must be a subdomain of %s or of the configured universe domain (%s)",
            DEFAULT_UNIVERSE_DOMAIN, effectiveUniverse));
  }

  private static IllegalArgumentException invalidSqlDataEndpoint(String endpoint, String reason) {
    return new IllegalArgumentException(
        String.format(
            "Invalid value for %s: %s, %s. To use a different endpoint, configure it with"
                + " ConnectorConfig.Builder.withSqlDataEndpoint() and a named connector.",
            CLOUD_SQL_SQL_DATA_ENDPOINT_PROPERTY, endpoint, reason));
  }

  /**
   * Converts the string property of IP types to a list by splitting by commas, and upper-casing.
   */
  private static List<IpType> listIpTypes(String cloudSqlIpTypes) {
    List<String> rawTypes = Splitter.on(',').splitToList(cloudSqlIpTypes);
    ArrayList<IpType> result = new ArrayList<>(rawTypes.size());
    for (String type : rawTypes) {
      if (type.trim().equalsIgnoreCase("PUBLIC")) {
        result.add(IpType.PUBLIC);
      } else if (type.trim().equalsIgnoreCase("PRIMARY")) {
        result.add(IpType.PUBLIC);
      } else if (type.trim().equalsIgnoreCase("PRIVATE")) {
        result.add(IpType.PRIVATE);
      } else if (type.trim().equalsIgnoreCase("PSC")) {
        result.add(IpType.PSC);
      } else if (type.trim().equalsIgnoreCase("SQL_DATA")
          || type.trim().equalsIgnoreCase("SQLDATA")) {
        result.add(IpType.SQL_DATA);
      } else {
        throw new IllegalArgumentException(
            "Unsupported IP type: " + type + " found in ipTypes parameter");
      }
    }
    return result;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof ConnectionConfig)) {
      return false;
    }
    ConnectionConfig config = (ConnectionConfig) o;
    return Objects.equals(cloudSqlInstance, config.cloudSqlInstance)
        && Objects.equals(namedConnector, config.namedConnector)
        && Objects.equals(unixSocketPath, config.unixSocketPath)
        && Objects.equals(ipTypes, config.ipTypes)
        && Objects.equals(authType, config.authType)
        && Objects.equals(domainName, config.domainName)
        && Objects.equals(connectorConfig, config.connectorConfig);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        cloudSqlInstance,
        namedConnector,
        unixSocketPath,
        ipTypes,
        authType,
        domainName,
        connectorConfig);
  }

  private ConnectionConfig(
      String cloudSqlInstance,
      String namedConnector,
      String unixSocketPath,
      List<IpType> ipTypes,
      AuthType authType,
      String unixSocketPathSuffix,
      String domainName,
      ConnectorConfig connectorConfig,
      String mdxClientProtocolType) {
    this.cloudSqlInstance = cloudSqlInstance;
    this.namedConnector = namedConnector;
    this.unixSocketPath = unixSocketPath;
    this.ipTypes = ipTypes;
    this.unixSocketPathSuffix = unixSocketPathSuffix;
    this.connectorConfig = connectorConfig;
    this.authType = authType;
    this.domainName = domainName;
    this.mdxClientProtocolType = mdxClientProtocolType;
  }

  /** Creates a new instance of the ConnectionConfig with an updated connectorConfig. */
  public ConnectionConfig withConnectorConfig(ConnectorConfig config) {
    return new ConnectionConfig(
        cloudSqlInstance,
        namedConnector,
        unixSocketPath,
        ipTypes,
        authType,
        unixSocketPathSuffix,
        domainName,
        config,
        mdxClientProtocolType);
  }

  /** Creates a new instance of the ConnectionConfig with an updated cloudSqlInstance. */
  public ConnectionConfig withCloudSqlInstance(String newCloudSqlInstance) {
    return new ConnectionConfig(
        newCloudSqlInstance,
        namedConnector,
        unixSocketPath,
        ipTypes,
        authType,
        unixSocketPathSuffix,
        domainName,
        connectorConfig,
        mdxClientProtocolType);
  }

  /** Creates a new instance of the ConnectionConfig with an updated cloudSqlInstance. */
  public ConnectionConfig withDomainName(String domainName) {
    return new ConnectionConfig(
        cloudSqlInstance,
        namedConnector,
        unixSocketPath,
        ipTypes,
        authType,
        unixSocketPathSuffix,
        domainName,
        connectorConfig,
        mdxClientProtocolType);
  }

  /** Creates a new instance of the ConnectionConfig with an updated clientProtocolType. */
  public ConnectionConfig withMdxClientProtocolType(String mdxClientProtocolType) {
    return new ConnectionConfig(
        cloudSqlInstance,
        namedConnector,
        unixSocketPath,
        ipTypes,
        authType,
        unixSocketPathSuffix,
        domainName,
        connectorConfig,
        mdxClientProtocolType);
  }

  public String getNamedConnector() {
    return namedConnector;
  }

  public String getCloudSqlInstance() {
    return cloudSqlInstance;
  }

  public String getUnixSocketPath() {
    return unixSocketPath;
  }

  public List<IpType> getIpTypes() {
    return ipTypes;
  }

  public String getUnixSocketPathSuffix() {
    return unixSocketPathSuffix;
  }

  public ConnectorConfig getConnectorConfig() {
    return connectorConfig;
  }

  public AuthType getAuthType() {
    return authType;
  }

  public String getDomainName() {
    return domainName;
  }

  public String getMdxClientProtocolType() {
    return mdxClientProtocolType;
  }

  /** The builder for the ConnectionConfig. */
  public static class Builder {

    private String cloudSqlInstance;
    private String namedConnector;
    private String unixSocketPath;
    private List<IpType> ipTypes = DEFAULT_IP_TYPE_LIST;
    private String unixSocketPathSuffix;
    private ConnectorConfig connectorConfig = new ConnectorConfig.Builder().build();
    private AuthType authType = DEFAULT_AUTH_TYPE;
    private String domainName;
    private String mdxClientProtocolType;

    /** Chained setter for CloudSqlInstance field. */
    public Builder withCloudSqlInstance(String cloudSqlInstance) {
      this.cloudSqlInstance = cloudSqlInstance;
      return this;
    }

    /** Chained setter for NamedConnector field. */
    public Builder withNamedConnector(String namedConnector) {
      this.namedConnector = namedConnector;
      return this;
    }

    /** Chained setter for ConnectorConfig field. */
    public Builder withConnectorConfig(ConnectorConfig connectorConfig) {
      this.connectorConfig = connectorConfig;
      return this;
    }

    /** Chained setter for UnixSocketPath field. */
    public Builder withUnixSocketPath(String unixSocketPath) {
      this.unixSocketPath = unixSocketPath;
      return this;
    }

    /** Chained setter for AuthType field. */
    public Builder withAuthType(AuthType authType) {
      this.authType = authType;
      return this;
    }

    /** Set ipTypes with a comma-delimited string. */
    public Builder withIpTypes(String ipTypes) {
      this.ipTypes = listIpTypes(ipTypes);
      return this;
    }

    /** Set ipTypes as a list of IpType. */
    public Builder withIpTypes(List<IpType> ipTypes) {
      this.ipTypes = ipTypes;
      return this;
    }

    /** Set domainName. */
    public Builder withDomainName(String domainName) {
      this.domainName = domainName;
      return this;
    }

    /** Chained setter for UnixSocketPathSuffix field. */
    public Builder withUnixSocketPathSuffix(String unixSocketPathSuffix) {
      this.unixSocketPathSuffix = unixSocketPathSuffix;
      return this;
    }

    /** Chained setter for MdxClientProtocolType field. */
    public Builder withMdxClientProtocolType(String mdxClientProtocolType) {
      this.mdxClientProtocolType = mdxClientProtocolType;
      return this;
    }

    /** Builds a new instance of {@code ConnectionConfig}. */
    public ConnectionConfig build() {
      return new ConnectionConfig(
          cloudSqlInstance,
          namedConnector,
          unixSocketPath,
          ipTypes,
          authType,
          unixSocketPathSuffix,
          domainName,
          connectorConfig,
          mdxClientProtocolType);
    }
  }
}
