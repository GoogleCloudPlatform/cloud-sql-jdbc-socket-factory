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

import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.services.sqladmin.SQLAdmin;
import com.google.api.services.sqladmin.model.ConnectSettings;
import com.google.api.services.sqladmin.model.DnsNameMapping;
import com.google.api.services.sqladmin.model.GenerateEphemeralCertRequest;
import com.google.api.services.sqladmin.model.GenerateEphemeralCertResponse;
import com.google.api.services.sqladmin.model.IpMapping;
import com.google.auth.oauth2.AccessToken;
import com.google.cloud.sql.AuthType;
import com.google.cloud.sql.ConnectorConfig;
import com.google.cloud.sql.IpType;
import com.google.cloud.sql.SecurityProviderLibrary;
import com.google.common.io.BaseEncoding;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.KeyStore.PasswordProtection;
import java.security.KeyStore.PrivateKeyEntry;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Class that encapsulates all logic for interacting with SQLAdmin API. */
class DefaultConnectionInfoRepository implements ConnectionInfoRepository {

  private static final String USER_PROJECT_HEADER_NAME = "X-Goog-User-Project";
  private static final Logger logger =
      LoggerFactory.getLogger(DefaultConnectionInfoRepository.class);
  private final SQLAdmin apiClient;
  private final SecurityProviderLibrary securityProviderLibrary;
  private final Set<String> warnedCnFallbackKeys = ConcurrentHashMap.newKeySet();
  private final BiConsumer<String, String> cnFallbackWarnLogger;
  private static final List<Integer> TERMINAL_STATUS_CODES = Arrays.asList(400, 401, 403, 404);

  DefaultConnectionInfoRepository(SQLAdmin apiClient) {
    this(apiClient, ConnectorConfig.DEFAULT_SECURITY_PROVIDER_LIBRARY);
  }

  DefaultConnectionInfoRepository(
      SQLAdmin apiClient, SecurityProviderLibrary securityProviderLibrary) {
    this(apiClient, securityProviderLibrary, InstanceCheckingTrustManger::logCnFallbackWarning);
  }

  DefaultConnectionInfoRepository(
      SQLAdmin apiClient,
      SecurityProviderLibrary securityProviderLibrary,
      BiConsumer<String, String> cnFallbackWarnLogger) {
    this.apiClient = apiClient;
    this.securityProviderLibrary =
        securityProviderLibrary == null
            ? ConnectorConfig.DEFAULT_SECURITY_PROVIDER_LIBRARY
            : securityProviderLibrary;
    this.cnFallbackWarnLogger =
        cnFallbackWarnLogger != null
            ? cnFallbackWarnLogger
            : InstanceCheckingTrustManger::logCnFallbackWarning;
  }

  void warnCnFallbackOnce(String domainName, String instanceConnectionName) {
    String key =
        InstanceCheckingTrustManger.normalizeDnsName(domainName) + "\0" + instanceConnectionName;
    if (warnedCnFallbackKeys.add(key)) {
      cnFallbackWarnLogger.accept(domainName, instanceConnectionName);
    }
  }

  private void checkDatabaseCompatibility(
      ConnectSettings instanceMetadata, AuthType authType, String connectionName) {
    if (authType == AuthType.IAM && instanceMetadata.getDatabaseVersion().contains("SQLSERVER")) {
      throw new IllegalArgumentException(
          String.format(
              "[%s] IAM Authentication is not supported for SQL Server instances.",
              connectionName));
    }
  }

  // Creates a Certificate object from a provided string.
  private List<Certificate> parseCertificateChain(String cert) throws CertificateException {
    byte[] certBytes = cert.getBytes(StandardCharsets.UTF_8);
    ByteArrayInputStream certStream = new ByteArrayInputStream(certBytes);
    List<Certificate> certificates = new ArrayList<>();
    while (certStream.available() > 0) {
      Certificate c = CertificateFactory.getInstance("X.509").generateCertificate(certStream);
      certificates.add(c);
    }
    return certificates;
  }

  private String generatePublicKeyCert(KeyPair keyPair) {
    // Format the public key as a PEM-encoded X.509 SubjectPublicKeyInfo (RFC 7468 "PUBLIC KEY").
    return "-----BEGIN PUBLIC KEY-----\n"
        + BaseEncoding.base64().withSeparator("\n", 64).encode(keyPair.getPublic().getEncoded())
        + "\n"
        + "-----END PUBLIC KEY-----\n";
  }

  /** Internal Use Only: Gets the instance data for the CloudSqlInstance from the API. */
  @Override
  public ConnectionInfo getConnectionInfoSync(
      CloudSqlInstanceName instanceName,
      AccessTokenSupplier accessTokenSupplier,
      AuthType authType,
      KeyPair keyPair) {
    Optional<AccessToken> token = null;
    try {
      token = accessTokenSupplier.get();
    } catch (IOException e) {
      throw new RuntimeException("Unable to create IAM Auth access token", e);
    }
    InstanceMetadata metadata = fetchMetadata(instanceName, authType);
    Certificate ephemeralCertificate =
        fetchEphemeralCertificate(keyPair, instanceName, token, authType);

    SslData sslContext =
        createSslData(keyPair, metadata, ephemeralCertificate, instanceName, authType);

    return createConnectionInfo(
        instanceName, authType, token, metadata, ephemeralCertificate, sslContext);
  }

  /** Internal Use Only: Gets the instance data for the CloudSqlInstance from the API. */
  @Override
  public ListenableFuture<ConnectionInfo> getConnectionInfo(
      CloudSqlInstanceName instanceName,
      AccessTokenSupplier accessTokenSupplier,
      AuthType authType,
      ListeningScheduledExecutorService executor,
      ListenableFuture<KeyPair> keyPair) {

    ListenableFuture<Optional<AccessToken>> token = executor.submit(accessTokenSupplier::get);

    // Fetch the metadata
    ListenableFuture<InstanceMetadata> metadataFuture =
        executor.submit(() -> fetchMetadata(instanceName, authType));

    // Fetch the ephemeral certificates
    ListenableFuture<Certificate> ephemeralCertificateFuture =
        Futures.whenAllComplete(keyPair, token)
            .call(
                () ->
                    fetchEphemeralCertificate(
                        Futures.getDone(keyPair), instanceName, Futures.getDone(token), authType),
                executor);

    // Once the API calls are complete, construct the SSLContext for the sockets
    ListenableFuture<SslData> sslContextFuture =
        Futures.whenAllComplete(metadataFuture, ephemeralCertificateFuture)
            .call(
                () ->
                    createSslData(
                        Futures.getDone(keyPair),
                        Futures.getDone(metadataFuture),
                        Futures.getDone(ephemeralCertificateFuture),
                        instanceName,
                        authType),
                executor);

    // Once both the SSLContext and Metadata are complete, return the results
    ListenableFuture<ConnectionInfo> done =
        Futures.whenAllComplete(metadataFuture, ephemeralCertificateFuture, sslContextFuture)
            .call(
                () ->
                    createConnectionInfo(
                        instanceName,
                        authType,
                        Futures.getDone(token),
                        Futures.getDone(metadataFuture),
                        Futures.getDone(ephemeralCertificateFuture),
                        Futures.getDone(sslContextFuture)),
                executor);

    done.addListener(
        () -> logger.debug(String.format("[%s] ALL FUTURES DONE", instanceName)), executor);
    return done;
  }

  private static ConnectionInfo createConnectionInfo(
      CloudSqlInstanceName instanceName,
      AuthType authType,
      Optional<AccessToken> token,
      InstanceMetadata metadata,
      Certificate ephemeralCertificate,
      SslData sslContext) {
    // Get expiration value for new cert
    X509Certificate x509Certificate = (X509Certificate) ephemeralCertificate;
    Instant expiration = x509Certificate.getNotAfter().toInstant();

    if (authType == AuthType.IAM) {
      expiration =
          DefaultAccessTokenSupplier.getTokenExpirationTime(token)
              .filter(
                  tokenExpiration ->
                      x509Certificate.getNotAfter().toInstant().isAfter(tokenExpiration))
              .orElse(x509Certificate.getNotAfter().toInstant());
    }

    logger.debug(
        "[{}] INSTANCE DATA DONE - Ephemeral cert id: {} cert expiration: {} token expiration: {}",
        instanceName,
        Base64.getEncoder().encodeToString(((X509Certificate) ephemeralCertificate).getSignature()),
        token
            .map(tok -> tok.getExpirationTime())
            .filter(time -> time != null)
            .map(time -> time.toInstant().toString())
            .orElse("(none)"));

    return new ConnectionInfo(metadata, sslContext, expiration);
  }

  String getApplicationName() {
    return apiClient.getApplicationName();
  }

  String getQuotaProject(String connectionName) {
    CloudSqlInstanceName instanceName = new CloudSqlInstanceName(connectionName);
    try {
      List<String> values =
          apiClient
              .connect()
              .get(instanceName.getProjectId(), instanceName.getInstanceId())
              .getRequestHeaders()
              .getHeaderStringValues(USER_PROJECT_HEADER_NAME);

      if (!values.isEmpty()) {
        return values.get(0);
      }

      return null;
    } catch (IOException ex) {
      throw addExceptionContext(ex, "[%s] Failed to get Quota Project", instanceName);
    }
  }

  /** Fetches the latest version of the instance's metadata using the Cloud SQL Admin API. */
  private InstanceMetadata fetchMetadata(CloudSqlInstanceName instanceName, AuthType authType) {
    try {
      ConnectSettings instanceMetadata =
          new ApiClientRetryingCallable<>(
                  () ->
                      apiClient
                          .connect()
                          .get(instanceName.getProjectId(), instanceName.getInstanceId())
                          .execute())
              .call();

      // Validate the instance will support the authenticated connection.
      if (!instanceMetadata.getRegion().equals(instanceName.getRegionId())) {
        throw new TerminalException(
            String.format(
                "[%s] The region specified for the Cloud SQL instance is"
                    + " incorrect. Please verify the instance connection name.",
                instanceName.getConnectionName()));
      }
      if (!instanceMetadata.getBackendType().equals("SECOND_GEN")) {
        throw new TerminalException(
            String.format(
                "[%s] Connections to Cloud SQL instance not supported - not a Second Generation "
                    + "instance.",
                instanceName.getConnectionName()));
      }

      checkDatabaseCompatibility(instanceMetadata, authType, instanceName.getConnectionName());

      Map<IpType, List<String>> ipAddrs = new HashMap<>();
      if (instanceMetadata.getIpAddresses() != null) {
        // Update the IP addresses and types need to connect with the instance.
        for (IpMapping addr : instanceMetadata.getIpAddresses()) {
          if ("PRIVATE".equals(addr.getType())) {
            ipAddrs.put(IpType.PRIVATE, Collections.singletonList(addr.getIpAddress()));
          } else if ("PRIMARY".equals(addr.getType())) {
            ipAddrs.put(IpType.PUBLIC, Collections.singletonList(addr.getIpAddress()));
          }
          // otherwise, we don't know how to handle this type, ignore it.
        }
      }

      // If PSC is enabled, resolve DnsName into IP address for PSC
      boolean pscEnabled =
          instanceMetadata.getPscEnabled() != null
              && instanceMetadata.getPscEnabled().booleanValue();

      if (pscEnabled) {
        // Search the dns_names field for the PSC DNS Name.
        List<String> pscDnsNames = new ArrayList<>();
        if (instanceMetadata.getDnsNames() != null) {
          for (DnsNameMapping dnm : instanceMetadata.getDnsNames()) {
            if ("PRIVATE_SERVICE_CONNECT".equals(dnm.getConnectionType())
                && "INSTANCE".equals(dnm.getDnsScope())) {
              String name = dnm.getName();
              if (name != null) {
                if (name.endsWith(".")) {
                  name = name.substring(0, name.length() - 1);
                }
                pscDnsNames.add(name);
              }
            }
          }
        }

        // If the psc dns name was not found, use the legacy dns_name field
        if (pscDnsNames.isEmpty()
            && instanceMetadata.getDnsName() != null
            && !instanceMetadata.getDnsName().isEmpty()) {
          String name = instanceMetadata.getDnsName();
          if (name.endsWith(".")) {
            name = name.substring(0, name.length() - 1);
          }
          pscDnsNames.add(name);
        }

        // If the psc dns name was found, add it to the ipaddrs map.
        if (!pscDnsNames.isEmpty()) {
          pscDnsNames.sort(
              (addr1, addr2) -> {
                String a1 = addr1.endsWith(".") ? addr1.substring(0, addr1.length() - 1) : addr1;
                String a2 = addr2.endsWith(".") ? addr2.substring(0, addr2.length() - 1) : addr2;
                boolean addr1IsPsc = a1.toLowerCase().endsWith(".sql-psc.goog");
                boolean addr2IsPsc = a2.toLowerCase().endsWith(".sql-psc.goog");
                if (addr1IsPsc && !addr2IsPsc) {
                  return -1; // addr1 comes first
                }
                if (!addr1IsPsc && addr2IsPsc) {
                  return 1; // addr2 comes first
                }
                return a1.compareTo(a2);
              });
          ipAddrs.put(IpType.PSC, pscDnsNames);
        }
      }

      // Verify the instance has at least one IP type assigned that can be used to connect.
      if (ipAddrs.isEmpty()) {
        throw new TerminalException(
            String.format(
                "[%s] Unable to connect to Cloud SQL instance: instance does not have an assigned "
                    + "IP address.",
                instanceName.getConnectionName()));
      }

      // Find a DNS name to use to validate the certificate from the dns_names field. Any
      // name in the list may be used to validate the server TLS certificate.
      // Fall back to legacy dns_name field if necessary.
      String serverName = null;
      if (ipAddrs.get(IpType.PSC) != null && !ipAddrs.get(IpType.PSC).isEmpty()) {
        serverName = ipAddrs.get(IpType.PSC).get(0);
      } else if (instanceMetadata.getDnsNames() != null
          && !instanceMetadata.getDnsNames().isEmpty()) {
        serverName = instanceMetadata.getDnsNames().get(0).getName();
      }
      if (serverName == null) {
        serverName = instanceMetadata.getDnsName();
      }
      if (serverName != null && serverName.endsWith(".")) {
        serverName = serverName.substring(0, serverName.length() - 1);
      }

      List<String> authoritativeDnsNames = collectAuthoritativeDnsNames(instanceMetadata);

      // Update the Server CA certificate used to create the SSL connection with the instance.
      try {
        List<Certificate> instanceCaCertificates =
            parseCertificateChain(instanceMetadata.getServerCaCert().getCert());

        logger.debug(String.format("[%s] METADATA DONE", instanceName));

        return new InstanceMetadata(
            instanceName,
            ipAddrs,
            instanceCaCertificates,
            isCasManagedCertificate(instanceMetadata.getServerCaMode()),
            serverName,
            authoritativeDnsNames,
            pscEnabled,
            instanceMetadata.getMdxProtocolSupport(),
            instanceMetadata.getDatabaseVersion());
      } catch (CertificateException ex) {
        throw new RuntimeException(
            String.format(
                "[%s] Unable to parse the server CA certificate for the Cloud SQL instance.",
                instanceName.getConnectionName()),
            ex);
      }
    } catch (Exception ex) {
      throw addExceptionContext(
          ex,
          String.format(
              "[%s] Failed to update metadata for Cloud SQL instance.",
              instanceName.getConnectionName()),
          instanceName);
    }
  }

  /**
   * Collects all authoritative DNS names returned by the Cloud SQL Admin API ConnectSettings
   * response: dnsNames, legacy dnsName, and non-Google-managed customSubjectAlternativeNames. Any
   * custom SAN matching a Google-managed Cloud SQL suffix (*.sql*.goog) is ignored as
   * defense-in-depth against a rogue BYOCA instance spoofing a victim's write endpoint or instance
   * DNS name.
   */
  private static List<String> collectAuthoritativeDnsNames(ConnectSettings instanceMetadata) {
    List<String> dnsNames = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    if (instanceMetadata.getDnsNames() != null) {
      for (DnsNameMapping dnm : instanceMetadata.getDnsNames()) {
        if (dnm != null) {
          addAuthoritativeDnsName(dnsNames, seen, dnm.getName());
        }
      }
    }
    addAuthoritativeDnsName(dnsNames, seen, instanceMetadata.getDnsName());
    if (instanceMetadata.getCustomSubjectAlternativeNames() != null) {
      for (String customSan : instanceMetadata.getCustomSubjectAlternativeNames()) {
        if (InstanceCheckingTrustManger.isGoogleManagedCloudSqlDomain(customSan)) {
          continue;
        }
        addAuthoritativeDnsName(dnsNames, seen, customSan);
      }
    }
    return Collections.unmodifiableList(dnsNames);
  }

  private static void addAuthoritativeDnsName(
      List<String> dnsNames, Set<String> seen, String name) {
    if (name == null || name.isEmpty()) {
      return;
    }
    String normalized =
        (name.endsWith(".") ? name.substring(0, name.length() - 1) : name).toLowerCase(Locale.ROOT);
    if (normalized.isEmpty()) {
      return;
    }
    if (seen.add(normalized)) {
      dnsNames.add(name);
    }
  }

  /**
   * Instances with serverCaMode == GOOGLE_MANAGED_INTERNAL_CA, CA_MODE_UNSPECIFIED, or serverCaMode
   * is null or empty use a legacy, non-standard server certificate validation strategy. In all
   * other cases, use standard TLS hostname validation using the SubjectAlternativeNames records.
   *
   * @param serverCaMode from the instance metadata.
   * @return true when the instance uses a CAS certificate, and should use standard validation.
   */
  private static boolean isCasManagedCertificate(String serverCaMode) {
    boolean useLegacyValidation =
        serverCaMode == null
            || serverCaMode.isEmpty()
            || "CA_MODE_UNSPECIFIED".equals(serverCaMode)
            || "GOOGLE_MANAGED_INTERNAL_CA".equals(serverCaMode);
    return !useLegacyValidation;
  }

  /**
   * Uses the Cloud SQL Admin API to create an ephemeral SSL certificate that is authenticated to
   * connect the Cloud SQL instance for up to 60 minutes.
   */
  private Certificate fetchEphemeralCertificate(
      KeyPair keyPair,
      CloudSqlInstanceName instanceName,
      Optional<AccessToken> accessTokenOptional,
      AuthType authType) {

    // Use the SQL Admin API to create a new ephemeral certificate.
    GenerateEphemeralCertRequest request =
        new GenerateEphemeralCertRequest().setPublicKey(generatePublicKeyCert(keyPair));

    if (authType == AuthType.IAM && accessTokenOptional.isPresent()) {
      AccessToken accessToken = accessTokenOptional.get();

      String token = accessToken.getTokenValue();
      request.setAccessToken(token);
    }
    GenerateEphemeralCertResponse response;
    try {
      response =
          new ApiClientRetryingCallable<>(
                  () ->
                      apiClient
                          .connect()
                          .generateEphemeralCert(
                              instanceName.getProjectId(), instanceName.getInstanceId(), request)
                          .execute())
              .call();
    } catch (Exception ex) {
      throw addExceptionContext(
          ex,
          String.format(
              "[%s] Failed to create ephemeral certificate for the Cloud SQL instance.",
              instanceName.getConnectionName()),
          instanceName);
    }

    // Parse the certificate from the response.
    Certificate ephemeralCertificate;
    try {
      // The response contains a single certificate. This uses the parseCertificateChain method
      // to parse the response, and then uses the first, and only, certificate.
      ephemeralCertificate = parseCertificateChain(response.getEphemeralCert().getCert()).get(0);
    } catch (CertificateException ex) {
      throw new RuntimeException(
          String.format(
              "[%s] Unable to parse the ephemeral certificate for the Cloud SQL instance.",
              instanceName.getConnectionName()),
          ex);
    }

    logger.debug(String.format("[%s %d] CERT DONE", instanceName, Thread.currentThread().getId()));

    return ephemeralCertificate;
  }

  /**
   * Creates a new SslData based on the provided parameters. It contains a SSLContext that will be
   * used to provide new SSLSockets authorized to connect to a Cloud SQL instance. It also contains
   * a KeyManagerFactory and a TrustManagerFactory that can be used by drivers to establish an SSL
   * tunnel.
   */
  private SslData createSslData(
      KeyPair keyPair,
      InstanceMetadata instanceMetadata,
      Certificate ephemeralCertificate,
      CloudSqlInstanceName instanceName,
      AuthType authType) {
    try {
      // Select the JSSE provider for this connector. A null provider means the JRE default. A
      // Conscrypt provider is a connector-scoped instance; the JVM-global provider list is never
      // modified.
      Provider provider = SecurityProviderFactory.resolve(securityProviderLibrary);

      KeyStore authKeyStore = KeyStore.getInstance(KeyStore.getDefaultType());
      authKeyStore.load(null, null);
      KeyStore.PrivateKeyEntry privateKey =
          new PrivateKeyEntry(keyPair.getPrivate(), new Certificate[] {ephemeralCertificate});
      authKeyStore.setEntry("ephemeral", privateKey, new PasswordProtection(new char[0]));
      SSLContext sslContext;

      try {
        sslContext = newSslContext("TLSv1.3", provider);
      } catch (NoSuchAlgorithmException ex) {
        if (authType == AuthType.IAM) {
          throw new RuntimeException(
              String.format(
                      "[%s] Unable to create a SSLContext for the Cloud SQL instance.",
                      instanceName.getConnectionName())
                  + " TLSv1.3 is not supported for your Java version and is required to connect"
                  + " using IAM authentication",
              ex);
        } else {
          logger.debug("TLSv1.3 is not supported for your Java version, fallback to TLSv1.2");
          sslContext = newSslContext("TLSv1.2", provider);
        }
      }

      // When Conscrypt serves the SSLContext, take the KeyManagerFactory from Conscrypt too. That
      // covers a connector-scoped Conscrypt provider and Conscrypt installed as the JVM's default
      // TLS provider (in which case `provider` above is null). The JRE's key manager checks the
      // client certificate chain against algorithm constraints derived from the handshake session.
      // With a Conscrypt socket that check can wrongly reject the ephemeral certificate (e.g. a
      // SHA256withRSA chain against a TLS 1.3 server that lists rsa_pkcs1_sha256 only in
      // signature_algorithms_cert), and the client would then send no certificate.
      Provider sslContextProvider = sslContext.getProvider();
      KeyManagerFactory kmf =
          SecurityProviderFactory.isConscrypt(sslContextProvider)
                  && sslContextProvider.getService("KeyManagerFactory", "PKIX") != null
              ? KeyManagerFactory.getInstance("PKIX", sslContextProvider)
              : KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      kmf.init(authKeyStore, new char[0]);

      // The InstanceCheckingTrustManagerFactory implements the custom certificate validation
      // logic. After using the standard TLS CA chain of trust, it will implement a custom
      // hostname verification to gracefully handle the hostnames in Cloud SQL server certificates.
      // When the SSLContext is served by Conscrypt, the trust managers are wrapped to work around
      // Conscrypt's "GENERIC" auth type. This looks at the provider of the SSLContext that was
      // just created, not at a value cached per JVM: the JVM's default TLS provider can change
      // at runtime (Security.insertProviderAt) between two certificate refreshes.
      TrustManagerFactory tmf =
          InstanceCheckingTrustManagerFactory.newInstance(
              instanceMetadata,
              ConscryptWorkaroundDelegatingTrustManger.isWorkaroundNeeded(sslContextProvider),
              this::warnCnFallbackOnce);

      sslContext.init(kmf.getKeyManagers(), tmf.getTrustManagers(), new SecureRandom());
      boolean sslContextSupportsPqc =
          SecurityProviderFactory.connectorContextSupportsX25519MlKem768(sslContext, provider);

      logger.debug(
          String.format(
              "[%s %d] SSL CONTEXT protocol=%s provider=%s",
              instanceName,
              Thread.currentThread().getId(),
              sslContext.getProtocol(),
              sslContext.getProvider().getName()));

      return new SslData(sslContext, kmf, tmf, securityProviderLibrary, sslContextSupportsPqc);
    } catch (GeneralSecurityException | IOException ex) {
      throw new RuntimeException(
          String.format(
              "[%s] Unable to create a SSLContext for the Cloud SQL instance.",
              instanceName.getConnectionName()),
          ex);
    }
  }

  private static SSLContext newSslContext(String protocol, Provider provider)
      throws NoSuchAlgorithmException {
    return provider == null
        ? SSLContext.getInstance(protocol)
        : SSLContext.getInstance(protocol, provider);
  }

  /**
   * Checks for common errors that can occur when interacting with the Cloud SQL Admin API, and adds
   * additional context to help the user troubleshoot them.
   *
   * @param ex exception thrown by the Admin API request
   * @param fallbackDesc generic description used as a fallback if no additional information can be
   *     provided to the user
   */
  private RuntimeException addExceptionContext(
      Exception ex, String fallbackDesc, CloudSqlInstanceName instanceName) {
    String reason = fallbackDesc;
    int statusCode = 0;

    // Verify we are able to extract a reason from an exception and the status code, or fallback to
    // a generic desc
    if (ex instanceof GoogleJsonResponseException) {
      GoogleJsonResponseException gjrEx = (GoogleJsonResponseException) ex;
      reason = gjrEx.getMessage();
      statusCode = gjrEx.getStatusCode();
    } else if (ex instanceof UnknownHostException) {
      statusCode = 404;
      reason = String.format("Host \"%s\" not found", ex.getMessage());
    } else {
      Matcher matcher = Pattern.compile("Error code (\\d+)").matcher(ex.getMessage());
      reason = ex.getMessage();
      if (matcher.find()) {
        statusCode = Integer.parseInt(matcher.group(1));
      }
    }

    // Check for commonly occurring user errors and add additional context
    String message =
        String.format(
            "[%s] The Google Cloud SQL Admin API failed for the project \"%s\". Reason: %s",
            instanceName.getConnectionName(), instanceName.getProjectId(), reason);

    if (TERMINAL_STATUS_CODES.contains(statusCode)) {
      return new TerminalException(message, ex);
    }
    // Fallback to the generic description
    return new RuntimeException(message, ex);
  }

  @Override
  public List<String> getAuthoritativeDnsNames(CloudSqlInstanceName instanceName) {
    try {
      ConnectSettings instanceMetadata =
          new ApiClientRetryingCallable<>(
                  () ->
                      apiClient
                          .connect()
                          .get(instanceName.getProjectId(), instanceName.getInstanceId())
                          .execute())
              .call();

      if (!instanceMetadata.getRegion().equals(instanceName.getRegionId())) {
        throw new TerminalException(
            String.format(
                "[%s] The region specified for the Cloud SQL instance is"
                    + " incorrect. Please verify the instance connection name.",
                instanceName.getConnectionName()));
      }
      if (!instanceMetadata.getBackendType().equals("SECOND_GEN")) {
        throw new TerminalException(
            String.format(
                "[%s] Connections to Cloud SQL instance not supported - not a Second Generation "
                    + "instance.",
                instanceName.getConnectionName()));
      }

      return collectAuthoritativeDnsNames(instanceMetadata);
    } catch (TerminalException ex) {
      throw ex;
    } catch (Exception ex) {
      throw addExceptionContext(
          ex,
          String.format(
              "[%s] Failed to fetch authoritative DNS names for Cloud SQL instance.",
              instanceName.getConnectionName()),
          instanceName);
    }
  }

  @Override
  public String resolveConnectionName(String region, String dnsName) {
    try {
      ConnectSettings settings =
          new ApiClientRetryingCallable<>(
                  () -> apiClient.connect().resolve(region, dnsName).execute())
              .call();
      return settings.getConnectionName();
    } catch (Exception ex) {
      throw new RuntimeException(
          String.format("Failed to resolve PSC DNS name %s in region %s", dnsName, region), ex);
    }
  }
}
