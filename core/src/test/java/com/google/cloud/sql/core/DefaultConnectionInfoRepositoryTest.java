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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.api.client.http.HttpStatusCodes;
import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.http.LowLevelHttpResponse;
import com.google.api.client.json.Json;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpRequest;
import com.google.api.client.testing.http.MockLowLevelHttpResponse;
import com.google.api.services.sqladmin.model.ConnectSettings;
import com.google.api.services.sqladmin.model.DnsNameMapping;
import com.google.cloud.sql.AuthType;
import com.google.cloud.sql.ConnectorConfig;
import com.google.cloud.sql.IpType;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import javax.net.ssl.SSLContext;
import org.bouncycastle.operator.OperatorCreationException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class DefaultConnectionInfoRepositoryTest {

  public static final String SAMPLE_PUBLIC_IP = "34.1.2.3";
  public static final String SAMPLE_PRIVATE_IP = "10.0.0.1";
  public static final String SAMPLE_PCS_DNS_NAME = "abcde.12345.us-central1.sql.goog";
  public static final String INSTANCE_CONNECTION_NAME = "p:r:i";
  public static final String DATABASE_VERSION = "POSTGRES14";
  public static final String DEFAULT_BASE_URL = "https://sqladmin.googleapis.com/";

  @Test
  public void testFetchInstanceData_returnsIpAddresses()
      throws ExecutionException, InterruptedException, GeneralSecurityException,
          OperatorCreationException {
    MockAdminApi mockAdminApi =
        buildMockAdminApi(INSTANCE_CONNECTION_NAME, DATABASE_VERSION, DEFAULT_BASE_URL, false);
    ConnectorConfig config = new ConnectorConfig.Builder().build();
    ConnectionInfoRepository repo =
        new StubConnectionInfoRepositoryFactory(mockAdminApi.getHttpTransport())
            .create(new StubCredentialFactory().create(), config);

    ConnectionInfo connectionInfo =
        repo.getConnectionInfo(
                new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
                () -> Optional.empty(),
                AuthType.PASSWORD,
                newTestExecutor(),
                Futures.immediateFuture(mockAdminApi.getClientKeyPair()))
            .get();
    assertThat(connectionInfo.getSslContext()).isInstanceOf(SSLContext.class);

    Map<IpType, List<String>> ipAddrs = connectionInfo.getIpAddrs();
    assertThat(ipAddrs.get(IpType.PUBLIC)).containsExactly(SAMPLE_PUBLIC_IP);
    assertThat(ipAddrs.get(IpType.PRIVATE)).containsExactly(SAMPLE_PRIVATE_IP);
    assertThat(ipAddrs.get(IpType.PSC)).containsExactly(SAMPLE_PCS_DNS_NAME);
  }

  @Test
  public void testFetchInstanceData_returnsPscForNonIpDatabase()
      throws ExecutionException, InterruptedException, GeneralSecurityException,
          OperatorCreationException {

    MockAdminApi mockAdminApi = new MockAdminApi();
    mockAdminApi.addConnectSettingsResponse(
        INSTANCE_CONNECTION_NAME,
        null,
        null,
        DATABASE_VERSION,
        SAMPLE_PCS_DNS_NAME,
        DEFAULT_BASE_URL,
        false);
    mockAdminApi.addGenerateEphemeralCertResponse(
        INSTANCE_CONNECTION_NAME, Duration.ofHours(1), DEFAULT_BASE_URL);
    ConnectorConfig config = new ConnectorConfig.Builder().build();

    ConnectionInfoRepository repo =
        new StubConnectionInfoRepositoryFactory(mockAdminApi.getHttpTransport())
            .create(new StubCredentialFactory().create(), config);

    ConnectionInfo connectionInfo =
        repo.getConnectionInfo(
                new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
                () -> Optional.empty(),
                AuthType.PASSWORD,
                newTestExecutor(),
                Futures.immediateFuture(mockAdminApi.getClientKeyPair()))
            .get();
    assertThat(connectionInfo.getSslContext()).isInstanceOf(SSLContext.class);

    Map<IpType, List<String>> ipAddrs = connectionInfo.getIpAddrs();
    assertThat(ipAddrs.get(IpType.PSC)).containsExactly(SAMPLE_PCS_DNS_NAME);
    assertThat(ipAddrs.size()).isEqualTo(1);
  }

  @Test
  public void testFetchInstanceData_legacyPscDns_returnsPscForNonIpDatabase()
      throws ExecutionException, InterruptedException, GeneralSecurityException,
          OperatorCreationException {

    MockAdminApi mockAdminApi = new MockAdminApi();
    mockAdminApi.addConnectSettingsResponse(
        INSTANCE_CONNECTION_NAME,
        null,
        null,
        DATABASE_VERSION,
        SAMPLE_PCS_DNS_NAME,
        DEFAULT_BASE_URL,
        true);
    mockAdminApi.addGenerateEphemeralCertResponse(
        INSTANCE_CONNECTION_NAME, Duration.ofHours(1), DEFAULT_BASE_URL);
    ConnectorConfig config = new ConnectorConfig.Builder().build();

    ConnectionInfoRepository repo =
        new StubConnectionInfoRepositoryFactory(mockAdminApi.getHttpTransport())
            .create(new StubCredentialFactory().create(), config);

    ConnectionInfo connectionInfo =
        repo.getConnectionInfo(
                new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
                () -> Optional.empty(),
                AuthType.PASSWORD,
                newTestExecutor(),
                Futures.immediateFuture(mockAdminApi.getClientKeyPair()))
            .get();
    assertThat(connectionInfo.getSslContext()).isInstanceOf(SSLContext.class);

    Map<IpType, List<String>> ipAddrs = connectionInfo.getIpAddrs();
    assertThat(ipAddrs.get(IpType.PSC)).containsExactly(SAMPLE_PCS_DNS_NAME);
    assertThat(ipAddrs.size()).isEqualTo(1);
  }

  private ListeningScheduledExecutorService newTestExecutor() {
    ScheduledThreadPoolExecutor executor =
        (ScheduledThreadPoolExecutor) Executors.newScheduledThreadPool(2);
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    //noinspection UnstableApiUsage
    return MoreExecutors.listeningDecorator(
        MoreExecutors.getExitingScheduledExecutorService(executor));
  }

  @Test
  public void testFetchInstanceData_throwsException_whenIamAuthnIsNotSupported()
      throws GeneralSecurityException, OperatorCreationException {
    MockAdminApi mockAdminApi =
        buildMockAdminApi(
            INSTANCE_CONNECTION_NAME, "SQLSERVER_2019_STANDARD", DEFAULT_BASE_URL, false);
    ConnectorConfig config = new ConnectorConfig.Builder().build();
    ConnectionInfoRepository repo =
        new StubConnectionInfoRepositoryFactory(mockAdminApi.getHttpTransport())
            .create(new StubCredentialFactory().create(), config);

    ExecutionException ex =
        assertThrows(
            ExecutionException.class,
            () -> {
              repo.getConnectionInfo(
                      new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
                      () -> Optional.empty(),
                      AuthType.IAM,
                      newTestExecutor(),
                      Futures.immediateFuture(mockAdminApi.getClientKeyPair()))
                  .get();
            });
    assertThat(ex)
        .hasMessageThat()
        .contains("[p:r:i] IAM Authentication is not supported for SQL Server instances");
  }

  @Test
  public void testFetchInstanceData_throwsException_whenRequestsTimeout()
      throws GeneralSecurityException, OperatorCreationException {
    MockAdminApi mockAdminApi =
        buildMockAdminApi(INSTANCE_CONNECTION_NAME, DATABASE_VERSION, DEFAULT_BASE_URL, false);
    ConnectorConfig config = new ConnectorConfig.Builder().build();
    ConnectionInfoRepository repo =
        new StubConnectionInfoRepositoryFactory(new BadConnectionFactory())
            .create(new StubCredentialFactory().create(), config);

    ExecutionException ex =
        assertThrows(
            ExecutionException.class,
            () -> {
              repo.getConnectionInfo(
                      new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
                      () -> {
                        throw new IOException("Fake connect timeout");
                      },
                      AuthType.IAM,
                      newTestExecutor(),
                      Futures.immediateFuture(mockAdminApi.getClientKeyPair()))
                  .get();
            });

    assertThat(ex.getCause()).hasMessageThat().contains("Fake connect timeout");
  }

  @Test
  public void testSetAdminUrl_FetchInstanceData_returnsIpAddresses()
      throws ExecutionException, InterruptedException, GeneralSecurityException,
          OperatorCreationException {

    String adminRootUrl = "https://googleapis.example.com/";
    String adminServicePath = "sqladmin/";
    String baseUrl = adminRootUrl + adminServicePath;
    MockAdminApi mockAdminApi =
        buildMockAdminApi(INSTANCE_CONNECTION_NAME, DATABASE_VERSION, baseUrl, false);
    ConnectorConfig config =
        new ConnectorConfig.Builder()
            .withAdminRootUrl(adminRootUrl)
            .withAdminServicePath(adminServicePath)
            .build();
    ConnectionInfoRepository repo =
        new StubConnectionInfoRepositoryFactory(mockAdminApi.getHttpTransport())
            .create(new StubCredentialFactory().create(), config);

    ConnectionInfo connectionInfo =
        repo.getConnectionInfo(
                new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
                () -> Optional.empty(),
                AuthType.PASSWORD,
                newTestExecutor(),
                Futures.immediateFuture(mockAdminApi.getClientKeyPair()))
            .get();
    assertThat(connectionInfo.getSslContext()).isInstanceOf(SSLContext.class);

    Map<IpType, List<String>> ipAddrs = connectionInfo.getIpAddrs();
    assertThat(ipAddrs.get(IpType.PUBLIC)).containsExactly(SAMPLE_PUBLIC_IP);
    assertThat(ipAddrs.get(IpType.PRIVATE)).containsExactly(SAMPLE_PRIVATE_IP);
    assertThat(ipAddrs.get(IpType.PSC)).containsExactly(SAMPLE_PCS_DNS_NAME);
  }

  @SuppressWarnings("SameParameterValue")
  private MockAdminApi buildMockAdminApi(
      String instanceConnectionName, String databaseVersion, String baseUrl, boolean legacyDnsName)
      throws GeneralSecurityException, OperatorCreationException {
    MockAdminApi mockAdminApi = new MockAdminApi();
    mockAdminApi.addConnectSettingsResponse(
        instanceConnectionName,
        SAMPLE_PUBLIC_IP,
        SAMPLE_PRIVATE_IP,
        databaseVersion,
        SAMPLE_PCS_DNS_NAME,
        baseUrl,
        legacyDnsName);
    mockAdminApi.addGenerateEphemeralCertResponse(
        instanceConnectionName, Duration.ofHours(1), baseUrl);
    return mockAdminApi;
  }

  @Test
  public void testFetchInstanceData_multiplePscDns_sorted()
      throws ExecutionException, InterruptedException, GeneralSecurityException,
          OperatorCreationException {

    MockAdminApi mockAdminApi = new MockAdminApi();
    List<DnsNameMapping> dnsNames =
        Arrays.asList(
            new DnsNameMapping()
                .setDnsScope("INSTANCE")
                .setConnectionType("PRIVATE_SERVICE_CONNECT")
                .setName("dns1.sql.goog"),
            new DnsNameMapping()
                .setDnsScope("INSTANCE")
                .setConnectionType("PRIVATE_SERVICE_CONNECT")
                .setName("dns2.sql-psc.goog"),
            new DnsNameMapping()
                .setDnsScope("INSTANCE")
                .setConnectionType("PRIVATE_SERVICE_CONNECT")
                .setName("dns3.sql.goog"));

    mockAdminApi.addConnectSettingsResponse(
        INSTANCE_CONNECTION_NAME, null, null, DATABASE_VERSION, dnsNames, DEFAULT_BASE_URL);
    mockAdminApi.addGenerateEphemeralCertResponse(
        INSTANCE_CONNECTION_NAME, Duration.ofHours(1), DEFAULT_BASE_URL);
    ConnectorConfig config = new ConnectorConfig.Builder().build();

    ConnectionInfoRepository repo =
        new StubConnectionInfoRepositoryFactory(mockAdminApi.getHttpTransport())
            .create(new StubCredentialFactory().create(), config);

    ConnectionInfo connectionInfo =
        repo.getConnectionInfo(
                new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
                () -> Optional.empty(),
                AuthType.PASSWORD,
                newTestExecutor(),
                Futures.immediateFuture(mockAdminApi.getClientKeyPair()))
            .get();
    assertThat(connectionInfo.getSslContext()).isInstanceOf(SSLContext.class);

    Map<IpType, List<String>> ipAddrs = connectionInfo.getIpAddrs();
    // Should be sorted: .sql-psc.goog first
    assertThat(ipAddrs.get(IpType.PSC))
        .containsExactly("dns2.sql-psc.goog", "dns1.sql.goog", "dns3.sql.goog")
        .inOrder();
    assertThat(ipAddrs.size()).isEqualTo(1);
  }

  @Test
  public void testFetchInstanceData_populatesDatabaseVersionAndIsPostgres()
      throws ExecutionException, InterruptedException, GeneralSecurityException,
          OperatorCreationException {
    MockAdminApi pgApi = new MockAdminApi();
    pgApi.addConnectSettingsResponse(
        INSTANCE_CONNECTION_NAME,
        SAMPLE_PUBLIC_IP,
        SAMPLE_PRIVATE_IP,
        "POSTGRES_15",
        SAMPLE_PCS_DNS_NAME,
        DEFAULT_BASE_URL,
        false);
    pgApi.addGenerateEphemeralCertResponse(
        INSTANCE_CONNECTION_NAME, Duration.ZERO, DEFAULT_BASE_URL);
    ConnectionInfoRepository pgRepo =
        new StubConnectionInfoRepositoryFactory(pgApi.getHttpTransport())
            .create(new StubCredentialFactory().create(), new ConnectorConfig.Builder().build());
    ConnectionInfo pgInfo =
        pgRepo
            .getConnectionInfo(
                new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
                () -> Optional.empty(),
                AuthType.IAM,
                newTestExecutor(),
                Futures.immediateFuture(pgApi.getClientKeyPair()))
            .get();
    assertThat(pgInfo.getDatabaseVersion()).isEqualTo("POSTGRES_15");
    assertThat(pgInfo.isPostgres()).isTrue();

    MockAdminApi mysqlApi = new MockAdminApi();
    mysqlApi.addConnectSettingsResponse(
        INSTANCE_CONNECTION_NAME,
        SAMPLE_PUBLIC_IP,
        SAMPLE_PRIVATE_IP,
        "MYSQL_8_0",
        SAMPLE_PCS_DNS_NAME,
        DEFAULT_BASE_URL,
        false);
    mysqlApi.addGenerateEphemeralCertResponse(
        INSTANCE_CONNECTION_NAME, Duration.ZERO, DEFAULT_BASE_URL);
    ConnectionInfoRepository mysqlRepo =
        new StubConnectionInfoRepositoryFactory(mysqlApi.getHttpTransport())
            .create(new StubCredentialFactory().create(), new ConnectorConfig.Builder().build());
    ConnectionInfo mysqlInfo =
        mysqlRepo
            .getConnectionInfo(
                new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
                () -> Optional.empty(),
                AuthType.IAM,
                newTestExecutor(),
                Futures.immediateFuture(mysqlApi.getClientKeyPair()))
            .get();
    assertThat(mysqlInfo.getDatabaseVersion()).isEqualTo("MYSQL_8_0");
    assertThat(mysqlInfo.isPostgres()).isFalse();
  }

  @Test
  public void testGenerateEphemeralCert_sendsAlgorithmAgnosticPkixPublicKeyPem_forRsaKey()
      throws Exception {
    MockAdminApi mockAdminApi =
        buildMockAdminApi(INSTANCE_CONNECTION_NAME, DATABASE_VERSION, DEFAULT_BASE_URL, false);
    ConnectorConfig config = new ConnectorConfig.Builder().build();
    ConnectionInfoRepository repo =
        new StubConnectionInfoRepositoryFactory(mockAdminApi.getHttpTransport())
            .create(new StubCredentialFactory().create(), config);

    repo.getConnectionInfo(
            new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
            () -> Optional.empty(),
            AuthType.PASSWORD,
            newTestExecutor(),
            Futures.immediateFuture(mockAdminApi.getClientKeyPair()))
        .get();

    assertThat(mockAdminApi.getCapturedPublicKeys()).hasSize(1);
    String pem = mockAdminApi.getCapturedPublicKeys().get(0);
    assertValidPkixPublicKeyPem(pem, "RSA", mockAdminApi.getClientKeyPair().getPublic());
  }

  @Test
  public void testGenerateEphemeralCert_sendsAlgorithmAgnosticPkixPublicKeyPem_forEcKey()
      throws Exception {
    KeyPairGenerator ecGenerator = KeyPairGenerator.getInstance("EC");
    ecGenerator.initialize(new ECGenParameterSpec("secp256r1"));
    KeyPair ecKeyPair = ecGenerator.generateKeyPair();

    MockAdminApi mockAdminApi = new MockAdminApi();
    mockAdminApi.addConnectSettingsResponse(
        INSTANCE_CONNECTION_NAME,
        SAMPLE_PUBLIC_IP,
        SAMPLE_PRIVATE_IP,
        DATABASE_VERSION,
        SAMPLE_PCS_DNS_NAME,
        DEFAULT_BASE_URL,
        false);
    mockAdminApi.addGenerateEphemeralCertResponse(
        INSTANCE_CONNECTION_NAME, ecKeyPair.getPublic(), Duration.ofHours(1), DEFAULT_BASE_URL);

    ConnectorConfig config = new ConnectorConfig.Builder().build();
    ConnectionInfoRepository repo =
        new StubConnectionInfoRepositoryFactory(mockAdminApi.getHttpTransport())
            .create(new StubCredentialFactory().create(), config);

    ConnectionInfo connectionInfo =
        repo.getConnectionInfoSync(
            new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
            () -> Optional.empty(),
            AuthType.PASSWORD,
            ecKeyPair);
    assertThat(connectionInfo.getSslContext()).isInstanceOf(SSLContext.class);

    assertThat(mockAdminApi.getCapturedPublicKeys()).hasSize(1);
    String pem = mockAdminApi.getCapturedPublicKeys().get(0);
    assertValidPkixPublicKeyPem(pem, "EC", ecKeyPair.getPublic());
  }

  private static void assertValidPkixPublicKeyPem(
      String pem, String algorithm, PublicKey expectedKey) throws GeneralSecurityException {
    String header = "-----BEGIN PUBLIC KEY-----\n";
    String footer = "\n-----END PUBLIC KEY-----\n";
    assertThat(pem).startsWith(header);
    assertThat(pem).endsWith(footer);
    assertThat(pem).doesNotContain("RSA PUBLIC KEY");

    // The Cloud SQL control plane decodes the body with a strict Base64 decoder, so a stray CR or
    // any other non-alphabet character is rejected there. Decode just as strictly here.
    assertThat(pem).doesNotContain("\r");

    String body = pem.substring(header.length(), pem.length() - footer.length());
    String[] lines = body.split("\n", -1);
    for (int i = 0; i < lines.length - 1; i++) {
      assertThat(lines[i].length()).isEqualTo(64);
    }
    assertThat(lines[lines.length - 1]).isNotEmpty();
    assertThat(lines[lines.length - 1].length()).isAtMost(64);

    byte[] derBytes = Base64.getDecoder().decode(String.join("", lines));
    PublicKey decoded =
        KeyFactory.getInstance(algorithm).generatePublic(new X509EncodedKeySpec(derBytes));
    assertThat(decoded).isEqualTo(expectedKey);
  }

  @Test
  public void testPscDns_withTrailingDots() throws Exception {
    MockAdminApi mockAdminApi = new MockAdminApi();
    List<DnsNameMapping> dnsNames =
        Arrays.asList(
            new DnsNameMapping()
                .setDnsScope("INSTANCE")
                .setConnectionType("PRIVATE_SERVICE_CONNECT")
                .setName("dns1.sql.goog."),
            new DnsNameMapping()
                .setDnsScope("INSTANCE")
                .setConnectionType("PRIVATE_SERVICE_CONNECT")
                .setName("dns2.sql-psc.goog."));

    mockAdminApi.addConnectSettingsResponse(
        INSTANCE_CONNECTION_NAME, null, null, DATABASE_VERSION, dnsNames, DEFAULT_BASE_URL);
    mockAdminApi.addGenerateEphemeralCertResponse(
        INSTANCE_CONNECTION_NAME, Duration.ofHours(1), DEFAULT_BASE_URL);
    ConnectorConfig config = new ConnectorConfig.Builder().build();

    ConnectionInfoRepository repo =
        new StubConnectionInfoRepositoryFactory(mockAdminApi.getHttpTransport())
            .create(new StubCredentialFactory().create(), config);

    ConnectionInfo connectionInfo =
        repo.getConnectionInfo(
                new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME),
                () -> Optional.empty(),
                AuthType.PASSWORD,
                newTestExecutor(),
                Futures.immediateFuture(mockAdminApi.getClientKeyPair()))
            .get();

    Map<IpType, List<String>> ipAddrs = connectionInfo.getIpAddrs();
    assertThat(ipAddrs.get(IpType.PSC))
        .containsExactly("dns2.sql-psc.goog", "dns1.sql.goog")
        .inOrder();
    assertThat(ipAddrs.size()).isEqualTo(1);
  }

  @Test
  public void testGetAuthoritativeDnsNames_rethrowsTerminalExceptionDirectly() {
    ConnectionInfoRepository wrongRegionRepo =
        newRepoWithConnectSettings("other-region", "SECOND_GEN");
    TerminalException regionEx =
        assertThrows(
            TerminalException.class,
            () ->
                wrongRegionRepo.getAuthoritativeDnsNames(
                    new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME)));
    assertThat(regionEx)
        .hasMessageThat()
        .contains("The region specified for the Cloud SQL instance is incorrect");
    assertThat(regionEx.getCause()).isNull();

    ConnectionInfoRepository firstGenRepo = newRepoWithConnectSettings("r", "FIRST_GEN");
    TerminalException backendEx =
        assertThrows(
            TerminalException.class,
            () ->
                firstGenRepo.getAuthoritativeDnsNames(
                    new CloudSqlInstanceName(INSTANCE_CONNECTION_NAME)));
    assertThat(backendEx).hasMessageThat().contains("not a Second Generation instance");
    assertThat(backendEx.getCause()).isNull();
  }

  private static ConnectionInfoRepository newRepoWithConnectSettings(
      String region, String backendType) {
    HttpTransport transport =
        new MockHttpTransport() {
          @Override
          public LowLevelHttpRequest buildRequest(String method, String url) {
            return new MockLowLevelHttpRequest() {
              @Override
              public LowLevelHttpResponse execute() throws IOException {
                ConnectSettings settings =
                    new ConnectSettings().setRegion(region).setBackendType(backendType);
                settings.setFactory(GsonFactory.getDefaultInstance());
                return new MockLowLevelHttpResponse()
                    .setContent(settings.toPrettyString())
                    .setContentType(Json.MEDIA_TYPE)
                    .setStatusCode(HttpStatusCodes.STATUS_CODE_OK);
              }
            };
          }
        };
    return new StubConnectionInfoRepositoryFactory(transport)
        .create(new StubCredentialFactory().create(), new ConnectorConfig.Builder().build());
  }
}
