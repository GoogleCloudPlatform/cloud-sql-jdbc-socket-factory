/*
 * Copyright 2026 Google LLC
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
import static org.junit.Assert.fail;

import com.google.api.services.sqladmin.SQLAdmin;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.cloud.sql.AuthType;
import com.google.cloud.sql.ConnectorConfig;
import com.google.cloud.sql.CredentialFactory;
import com.google.cloud.sql.v1beta4.SqlDataServiceGrpc;
import com.google.cloud.sql.v1beta4.StreamSqlDataRequest;
import com.google.cloud.sql.v1beta4.StreamSqlDataResponse;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.grpc.EquivalentAddressGroup;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.NameResolver;
import io.grpc.NameResolverProvider;
import io.grpc.NameResolverRegistry;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusOr;
import io.grpc.TlsServerCredentials;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.KeyManagerFactory;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * End-to-end loopback verification that sovereign credentials cannot leak bearer tokens to Google
 * Default Universe endpoints via {@link ApplicationDefaultCredentialFactory}, {@link
 * FileCredentialFactory}, {@link DefaultConnectionInfoRepository}, {@link
 * ServiceAccountImpersonatingCredentialFactory}, or {@link SqlDataClient}.
 */
@RunWith(JUnit4.class)
public class CloudSqlUniverseDomainGuardTest extends CloudSqlCoreTestingBase {

  private static final String SOVEREIGN_UNIVERSE = "test-universe.test";
  private static final String GDU_UNIVERSE = "googleapis.com";
  private static final String TARGET_SA = "target-sa@test-proj.iam.gserviceaccount.com";
  private static final String SOURCE_OAUTH_TOKEN = "sovereign-source-oauth-token-csql";
  private static final String LIVE_SOVEREIGN_ADMIN_TOKEN = "SOVEREIGN-IMPERSONATED-ADMIN-TOKEN";
  private static final String LIVE_SOVEREIGN_LOGIN_TOKEN = "SOVEREIGN-IMPERSONATED-LOGIN-TOKEN";
  private static final String KEYSTORE_PASSWORD = "changeit";

  private static Path tlsWorkDir;
  private static Path pkcs12KeystorePath;

  @BeforeClass
  public static void setUpTlsKeystore() throws Exception {
    tlsWorkDir = Files.createTempDirectory("csql_gdu_tls_");
    pkcs12KeystorePath = tlsWorkDir.resolve("gdu_loopback.p12");
    String keytoolBin =
        Paths.get(System.getProperty("java.home"), "bin", "keytool").toAbsolutePath().toString();
    Process process =
        new ProcessBuilder(
                keytoolBin,
                "-genkeypair",
                "-alias",
                "gdu",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-sigalg",
                "SHA256withRSA",
                "-validity",
                "2",
                "-dname",
                "CN=sqladmin.googleapis.com",
                "-ext",
                "SAN=dns:sqladmin.googleapis.com,ip:127.0.0.1",
                "-keystore",
                pkcs12KeystorePath.toString(),
                "-storetype",
                "PKCS12",
                "-storepass",
                KEYSTORE_PASSWORD)
            .redirectErrorStream(true)
            .start();
    if (!process.waitFor(20, TimeUnit.SECONDS) || process.exitValue() != 0) {
      throw new IllegalStateException("keytool failed generating loopback TLS keystore");
    }
  }

  @AfterClass
  public static void tearDownTlsKeystore() throws Exception {
    if (tlsWorkDir != null && Files.exists(tlsWorkDir)) {
      try (Stream<Path> walk = Files.walk(tlsWorkDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  @Test
  public void adcImpersonatedCredentials_omittedUniverseDomain_preventsCrossUniverseLeakToSqlAdmin()
      throws Exception {
    try (LoopbackHarness harness = new LoopbackHarness()) {
      Path adcJson = harness.writeImpersonatedAdcJson(SOVEREIGN_UNIVERSE);
      Map<String, String> result =
          runChildProbe(
              "SQLADMIN_ADC_OMITTED_UNIVERSE",
              ImmutableMap.of("GOOGLE_APPLICATION_CREDENTIALS", adcJson.toString()),
              ImmutableMap.of(
                  "probe.gduHttpPort", String.valueOf(harness.gduHttpPort()),
                  "probe.gduGrpcPort", String.valueOf(harness.gduGrpcPort()),
                  "probe.adcPath", adcJson.toString()));

      assertThat(result.get("DEFAULT_SQLADMIN_ROOT_URL"))
          .isEqualTo("https://sqladmin.googleapis.com/");
      assertThat(result.get("DEFAULT_SQLADMIN_UNIVERSE")).isEqualTo(GDU_UNIVERSE);
      assertThat(result.get("OUTCOME")).isEqualTo("BLOCKED");
      assertThat(result.get("ERROR"))
          .contains(
              "Universe domain googleapis.com in source credentials does not match"
                  + " test-universe.test");
      assertThat(harness.oauthTokenHits.get()).isEqualTo(0);
      assertThat(harness.iamGenerateAccessTokenHits.get()).isEqualTo(0);
      assertThat(harness.gduHttpAuthHeaders).isEmpty();
    }
  }

  @Test
  public void adcWellKnownImpersonatedCredentials_preventsCrossUniverseLeakToSqlAdmin()
      throws Exception {
    try (LoopbackHarness harness = new LoopbackHarness()) {
      Path cloudsdkDir = Files.createTempDirectory("csql_cloudsdk_");
      try {
        Path adcJson = harness.writeImpersonatedAdcJson(SOVEREIGN_UNIVERSE);
        Path wellKnownAdc = cloudsdkDir.resolve("application_default_credentials.json");
        Files.copy(adcJson, wellKnownAdc);

        Map<String, String> result =
            runChildProbe(
                "SQLADMIN_ADC_OMITTED_UNIVERSE",
                ImmutableMap.of("CLOUDSDK_CONFIG", cloudsdkDir.toString()),
                ImmutableMap.of(
                    "probe.gduHttpPort", String.valueOf(harness.gduHttpPort()),
                    "probe.gduGrpcPort", String.valueOf(harness.gduGrpcPort()),
                    "probe.adcPath", wellKnownAdc.toString()));

        assertThat(result.get("OUTCOME")).isEqualTo("BLOCKED");
        assertThat(result.get("ERROR"))
            .contains(
                "Universe domain googleapis.com in source credentials does not match"
                    + " test-universe.test");
        assertThat(harness.oauthTokenHits.get()).isEqualTo(0);
        assertThat(harness.iamGenerateAccessTokenHits.get()).isEqualTo(0);
        assertThat(harness.gduHttpAuthHeaders).isEmpty();
      } finally {
        try (Stream<Path> walk = Files.walk(cloudsdkDir)) {
          walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
      }
    }
  }

  @Test
  public void fileImpersonatedCredentials_omittedUniverseDomain_preventsCrossUniverseLeakToSqlData()
      throws Exception {
    try (LoopbackHarness harness = new LoopbackHarness()) {
      Path adcJson = harness.writeImpersonatedAdcJson(SOVEREIGN_UNIVERSE);
      Map<String, String> result =
          runChildProbe(
              "SQLDATA_FILE_OMITTED_UNIVERSE",
              ImmutableMap.of(),
              ImmutableMap.of(
                  "probe.gduHttpPort", String.valueOf(harness.gduHttpPort()),
                  "probe.gduGrpcPort", String.valueOf(harness.gduGrpcPort()),
                  "probe.adcPath", adcJson.toString()));

      assertThat(result.get("OUTCOME")).isEqualTo("BLOCKED");
      assertThat(result.get("ERROR"))
          .contains(
              "Universe domain googleapis.com in source credentials does not match"
                  + " test-universe.test");
      assertThat(harness.oauthTokenHits.get()).isEqualTo(0);
      assertThat(harness.iamGenerateAccessTokenHits.get()).isEqualTo(0);
      assertThat(harness.gduGrpcAuthHeaders).isEmpty();
    }
  }

  @Test
  public void sqlDataClient_explicitSovereignUniverseDomain_enforcesUniverseDomainAndEndpoint()
      throws Exception {
    try (LoopbackHarness harness = new LoopbackHarness()) {
      Path noUniverseImpersonatedJson = harness.writeImpersonatedAdcJson(null);
      Map<String, String> result =
          runChildProbe(
              "SQLDATA_EXPLICIT_SOVEREIGN_CONFIG_UNIVERSE",
              ImmutableMap.of(),
              ImmutableMap.of(
                  "probe.gduHttpPort", String.valueOf(harness.gduHttpPort()),
                  "probe.gduGrpcPort", String.valueOf(harness.gduGrpcPort()),
                  "probe.adcPath", noUniverseImpersonatedJson.toString()));

      assertThat(result.get("RESOLVED_SQLDATA_ENDPOINT")).isEqualTo("sqladmin.test-universe.test");
      assertThat(result.get("OUTCOME")).isEqualTo("BLOCKED");
      assertThat(result.get("ERROR"))
          .contains("does not match the universe domain found in the credentials");
      assertThat(harness.oauthTokenHits.get()).isEqualTo(0);
      assertThat(harness.iamGenerateAccessTokenHits.get()).isEqualTo(0);
      assertThat(harness.gduGrpcAuthHeaders).isEmpty();
    }
  }

  @Test
  public void sqlDataClient_universeDomainEnvVar_enforcesUniverseDomainAndEndpoint()
      throws Exception {
    try (LoopbackHarness harness = new LoopbackHarness()) {
      Path gduImpersonatedJson = harness.writeImpersonatedAdcJson(GDU_UNIVERSE);
      Map<String, String> result =
          runChildProbe(
              "SQLDATA_ENV_UNIVERSE_MISMATCH",
              ImmutableMap.of("GOOGLE_CLOUD_UNIVERSE_DOMAIN", SOVEREIGN_UNIVERSE),
              ImmutableMap.of(
                  "probe.gduHttpPort", String.valueOf(harness.gduHttpPort()),
                  "probe.gduGrpcPort", String.valueOf(harness.gduGrpcPort()),
                  "probe.adcPath", gduImpersonatedJson.toString()));

      assertThat(result.get("RESOLVED_SQLDATA_ENDPOINT")).isEqualTo("sqladmin.test-universe.test");
      assertThat(result.get("OUTCOME")).isEqualTo("BLOCKED");
      assertThat(result.get("ERROR"))
          .contains("does not match the universe domain found in the credentials");
      assertThat(harness.oauthTokenHits.get()).isEqualTo(0);
      assertThat(harness.iamGenerateAccessTokenHits.get()).isEqualTo(0);
      assertThat(harness.gduGrpcAuthHeaders).isEmpty();
    }
  }

  @Test
  public void serviceAccountImpersonation_withSovereignServiceAccount_preservesUniverseDomain()
      throws Exception {
    super.setup();
    Path tempDir = Files.createTempDirectory("csql_sa_imp_");
    ListeningScheduledExecutorService exec = InternalConnectorRegistry.getDefaultExecutor();
    try {
      KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
      kpg.initialize(2048);
      KeyPair kp = kpg.generateKeyPair();
      String pkcs8Base64 = Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded());
      String pem =
          "-----BEGIN PRIVATE KEY-----\\n" + pkcs8Base64 + "\\n-----END PRIVATE KEY-----\\n";
      String saJson =
          "{\n"
              + "  \"type\": \"service_account\",\n"
              + "  \"project_id\": \"test-proj\",\n"
              + "  \"private_key_id\": \"key-1\",\n"
              + "  \"private_key\": \""
              + pem
              + "\",\n"
              + "  \"client_email\": \"source-sa@test-proj.iam.gserviceaccount.com\",\n"
              + "  \"client_id\": \"1234567890\",\n"
              + "  \"token_uri\": \"https://oauth2."
              + SOVEREIGN_UNIVERSE
              + "/token\",\n"
              + "  \"universe_domain\": \""
              + SOVEREIGN_UNIVERSE
              + "\"\n"
              + "}\n";
      Path saFile = tempDir.resolve("sa_sovereign.json");
      Files.write(saFile, saJson.getBytes(StandardCharsets.UTF_8));

      FakeSslServer sslServer = new FakeSslServer();
      int port = sslServer.start(PUBLIC_IP);
      ConnectionInfoRepositoryFactory factory =
          new StubConnectionInfoRepositoryFactory(fakeSuccessHttpTransport(Duration.ofSeconds(0)));
      InternalConnectorRegistry registry =
          new InternalConnectorRegistry(
              clientKeyPair, factory, stubCredentialFactoryProvider, port, 5000L, exec);

      ConnectorConfig matchingConfig =
          new ConnectorConfig.Builder()
              .withGoogleCredentialsPath(saFile.toString())
              .withTargetPrincipal(TARGET_SA)
              .withUniverseDomain(SOVEREIGN_UNIVERSE)
              .build();
      assertThat(matchingConfig.getSqlDataEndpoint()).isEqualTo("sqladmin." + SOVEREIGN_UNIVERSE);
      registry.register("sovereign-impersonated", matchingConfig);

      ConnectorConfig mismatchedConfig =
          new ConnectorConfig.Builder()
              .withGoogleCredentialsPath(saFile.toString())
              .withTargetPrincipal(TARGET_SA)
              .withUniverseDomain(GDU_UNIVERSE)
              .build();
      IllegalStateException ex =
          assertThrows(
              IllegalStateException.class,
              () -> registry.register("mismatched-gdu", mismatchedConfig));
      assertThat(ex)
          .hasMessageThat()
          .contains("The configured universe domain (googleapis.com) does not match");
      registry.shutdown();
    } finally {
      exec.shutdownNow();
      try (Stream<Path> walk = Files.walk(tempDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static Map<String, String> runChildProbe(
      String mode, Map<String, String> envOverrides, Map<String, String> sysProps)
      throws Exception {
    Path tempDir = Files.createTempDirectory("csql_imp_child_");
    try {
      Path emptyHome = Files.createDirectories(tempDir.resolve("home"));
      Path stdoutFile = tempDir.resolve("stdout.txt");
      Path stderrFile = tempDir.resolve("stderr.txt");

      String javaBin =
          Paths.get(System.getProperty("java.home"), "bin", "java").toAbsolutePath().toString();
      List<String> cmd = new ArrayList<>();
      cmd.add(javaBin);
      cmd.add("-Duser.home=" + emptyHome);
      cmd.add("-Djavax.net.ssl.trustStore=" + pkcs12KeystorePath);
      cmd.add("-Djavax.net.ssl.trustStorePassword=" + KEYSTORE_PASSWORD);
      cmd.add("-Djavax.net.ssl.trustStoreType=PKCS12");
      for (Map.Entry<String, String> entry : sysProps.entrySet()) {
        cmd.add("-D" + entry.getKey() + "=" + entry.getValue());
      }
      cmd.add("-cp");
      cmd.add(System.getProperty("java.class.path"));
      cmd.add(ChildProbe.class.getName());
      cmd.add(mode);

      ProcessBuilder pb = new ProcessBuilder(cmd);
      Map<String, String> env = pb.environment();
      env.remove("GOOGLE_APPLICATION_CREDENTIALS");
      env.remove("GOOGLE_CLOUD_UNIVERSE_DOMAIN");
      env.put("CLOUDSDK_CONFIG", emptyHome.toString());
      env.put("NO_GCE_CHECK", "true");
      env.putAll(envOverrides);

      pb.redirectOutput(stdoutFile.toFile());
      pb.redirectError(stderrFile.toFile());

      Process process = pb.start();
      if (!process.waitFor(30, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        fail("Timed out waiting for ChildProbe in mode " + mode);
      }
      String stdout = new String(Files.readAllBytes(stdoutFile), StandardCharsets.UTF_8);
      String stderr = new String(Files.readAllBytes(stderrFile), StandardCharsets.UTF_8);
      if (process.exitValue() != 0) {
        fail(
            "ChildProbe failed ("
                + process.exitValue()
                + ")\nstdout:\n"
                + stdout
                + "\nstderr:\n"
                + stderr);
      }
      Map<String, String> parsed = new LinkedHashMap<>();
      for (String line : stdout.split("\n")) {
        int idx = line.indexOf('=');
        if (idx > 0) {
          parsed.put(line.substring(0, idx).trim(), line.substring(idx + 1).trim());
        }
      }
      return parsed;
    } finally {
      try (Stream<Path> walk = Files.walk(tempDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  /** Child JVM runner executing real connector code paths with isolated ADC env and TLS trust. */
  public static final class ChildProbe {
    public static void main(String[] args) throws Exception {
      String mode = args[0];
      int gduHttpPort = Integer.parseInt(System.getProperty("probe.gduHttpPort"));
      int gduGrpcPort = Integer.parseInt(System.getProperty("probe.gduGrpcPort"));
      String adcPath = System.getProperty("probe.adcPath");

      NameResolverRegistry.getDefaultRegistry()
          .register(new LoopbackDnsNameResolverProvider(gduGrpcPort));

      if ("SQLADMIN_ADC_OMITTED_UNIVERSE".equals(mode)) {
        DefaultConnectionInfoRepositoryFactory repoFactory =
            new DefaultConnectionInfoRepositoryFactory("cloud-sql-jdbc-test/1.31.1");
        ConnectorConfig defaultConfig = new ConnectorConfig.Builder().build();
        DefaultConnectionInfoRepository inspectRepo =
            repoFactory.create(request -> {}, defaultConfig);
        Field apiClientField = DefaultConnectionInfoRepository.class.getDeclaredField("apiClient");
        apiClientField.setAccessible(true);
        SQLAdmin defaultSqlAdmin = (SQLAdmin) apiClientField.get(inspectRepo);
        System.out.println("DEFAULT_SQLADMIN_ROOT_URL=" + defaultSqlAdmin.getRootUrl());
        System.out.println("DEFAULT_SQLADMIN_UNIVERSE=" + defaultSqlAdmin.getUniverseDomain());

        try {
          ApplicationDefaultCredentialFactory adcFactory =
              new ApplicationDefaultCredentialFactory();
          ConnectorConfig loopbackAdminConfig =
              new ConnectorConfig.Builder()
                  .withAdminRootUrl("http://127.0.0.1:" + gduHttpPort + "/")
                  .build();
          DefaultConnectionInfoRepository repo =
              repoFactory.create(adcFactory.create(), loopbackAdminConfig);
          DefaultAccessTokenSupplier tokenSupplier = new DefaultAccessTokenSupplier(adcFactory);
          KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
          kpg.initialize(2048);
          KeyPair keyPair = kpg.generateKeyPair();
          ListeningScheduledExecutorService exec =
              MoreExecutors.listeningDecorator(Executors.newScheduledThreadPool(2));
          try {
            repo.getConnectionInfo(
                    new CloudSqlInstanceName("test-proj:us-central1:test-inst"),
                    tokenSupplier,
                    AuthType.IAM,
                    exec,
                    Futures.immediateFuture(keyPair))
                .get(10, TimeUnit.SECONDS);
          } finally {
            exec.shutdownNow();
          }
          System.out.println("OUTCOME=COMPLETED_CALL");
        } catch (Throwable t) {
          System.out.println("OUTCOME=BLOCKED");
          System.out.println("ERROR=" + flattenMessages(t));
        }
        return;
      }

      if ("SQLDATA_FILE_OMITTED_UNIVERSE".equals(mode)) {
        try {
          FileCredentialFactory fileFactory = new FileCredentialFactory(adcPath);
          ConnectorConfig config =
              new ConnectorConfig.Builder()
                  .withGoogleCredentialsPath(adcPath)
                  .withSqlDataStreamTimeout(Duration.ofSeconds(5))
                  .build();
          SqlDataClient sqlDataClient = new SqlDataClient(config, fileFactory, "csql-test");
          try {
            Socket sock =
                sqlDataClient.connect(
                    new CloudSqlInstanceName("test-proj:us-central1:test-inst"), 3000);
            try {
              sock.getInputStream().read();
            } finally {
              sock.close();
            }
          } finally {
            sqlDataClient.close();
          }
          System.out.println("OUTCOME=COMPLETED_CALL");
        } catch (Throwable t) {
          System.out.println("OUTCOME=BLOCKED");
          System.out.println("ERROR=" + flattenMessages(t));
        }
        return;
      }

      if ("SQLDATA_EXPLICIT_SOVEREIGN_CONFIG_UNIVERSE".equals(mode)
          || "SQLDATA_ENV_UNIVERSE_MISMATCH".equals(mode)) {
        GoogleCredentials rawImpersonated;
        try (InputStream in = Files.newInputStream(Paths.get(adcPath))) {
          rawImpersonated =
              GoogleCredentials.fromStream(in)
                  .createScoped(
                      Collections.singletonList("https://www.googleapis.com/auth/cloud-platform"));
        }
        ConnectorConfig.Builder builder =
            new ConnectorConfig.Builder()
                .withGoogleCredentials(rawImpersonated)
                .withSqlDataStreamTimeout(Duration.ofSeconds(5));
        if ("SQLDATA_EXPLICIT_SOVEREIGN_CONFIG_UNIVERSE".equals(mode)) {
          builder.withUniverseDomain(SOVEREIGN_UNIVERSE);
        }
        ConnectorConfig config = builder.build();
        System.out.println("RESOLVED_SQLDATA_ENDPOINT=" + config.getSqlDataEndpoint());
        CredentialFactory constantFactory = new ConstantCredentialFactory(rawImpersonated);
        SqlDataClient sqlDataClient = new SqlDataClient(config, constantFactory, "csql-test");
        try {
          Socket sock =
              sqlDataClient.connect(
                  new CloudSqlInstanceName("test-proj:us-central1:test-inst"), 3000);
          try {
            sock.getInputStream().read();
          } finally {
            sock.close();
          }
          System.out.println("OUTCOME=COMPLETED_CALL");
        } catch (Throwable t) {
          System.out.println("OUTCOME=BLOCKED");
          System.out.println("ERROR=" + flattenMessages(t));
        } finally {
          sqlDataClient.close();
        }
      }
    }

    private static String flattenMessages(Throwable t) {
      StringBuilder sb = new StringBuilder();
      Throwable cur = t;
      while (cur != null) {
        if (cur.getMessage() != null) {
          if (sb.length() > 0) {
            sb.append(" | ");
          }
          sb.append(cur.getMessage().replace('\n', ' '));
        }
        cur = cur.getCause();
      }
      return sb.toString();
    }
  }

  /** Routes sqladmin.googleapis.com and sqladmin.test-universe.test to loopback without DNS. */
  private static final class LoopbackDnsNameResolverProvider extends NameResolverProvider {
    private final int gduGrpcPort;

    LoopbackDnsNameResolverProvider(int gduGrpcPort) {
      this.gduGrpcPort = gduGrpcPort;
    }

    @Override
    protected boolean isAvailable() {
      return true;
    }

    @Override
    protected int priority() {
      return 10;
    }

    @Override
    public String getDefaultScheme() {
      return "dns";
    }

    @Override
    public NameResolver newNameResolver(URI targetUri, NameResolver.Args args) {
      String rawAuthority =
          targetUri.getPath() != null && targetUri.getPath().startsWith("/")
              ? targetUri.getPath().substring(1)
              : targetUri.getSchemeSpecificPart();
      return new NameResolver() {
        @Override
        public String getServiceAuthority() {
          return rawAuthority;
        }

        @Override
        public void start(Listener2 listener) {
          listener.onResult(
              ResolutionResult.newBuilder()
                  .setAddressesOrError(
                      StatusOr.fromValue(
                          Collections.singletonList(
                              new EquivalentAddressGroup(
                                  new InetSocketAddress("127.0.0.1", gduGrpcPort)))))
                  .build());
        }

        @Override
        public void shutdown() {}
      };
    }
  }

  /** Real loopback sovereign STS/IAM HTTP server + GDU HTTP & TLS gRPC capture servers. */
  private static final class LoopbackHarness implements Closeable {
    private static final Metadata.Key<String> AUTHORIZATION_KEY =
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    final AtomicInteger oauthTokenHits = new AtomicInteger();
    final AtomicInteger iamGenerateAccessTokenHits = new AtomicInteger();
    final List<String> gduHttpAuthHeaders = new CopyOnWriteArrayList<>();
    final List<String> gduGrpcAuthHeaders = new CopyOnWriteArrayList<>();

    private final Path tempDir;
    private final HttpServer sovereignAuthServer;
    private final HttpServer gduHttpServer;
    private final ExecutorService httpExecutor;
    private final Server gduGrpcServer;

    LoopbackHarness() throws Exception {
      this.tempDir = Files.createTempDirectory("csql_loopback_");
      this.httpExecutor = Executors.newCachedThreadPool();

      this.sovereignAuthServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      this.sovereignAuthServer.setExecutor(httpExecutor);
      this.sovereignAuthServer.createContext("/token", this::handleOAuthToken);
      this.sovereignAuthServer.createContext("/v1/", this::handleIamCredentials);
      this.sovereignAuthServer.start();

      this.gduHttpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      this.gduHttpServer.setExecutor(httpExecutor);
      this.gduHttpServer.createContext("/", this::handleGduSqlAdmin);
      this.gduHttpServer.start();

      KeyStore ks = KeyStore.getInstance("PKCS12");
      try (InputStream in = Files.newInputStream(pkcs12KeystorePath)) {
        ks.load(in, KEYSTORE_PASSWORD.toCharArray());
      }
      KeyManagerFactory kmf =
          KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      kmf.init(ks, KEYSTORE_PASSWORD.toCharArray());

      ServerInterceptor captureInterceptor =
          new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                ServerCall<ReqT, RespT> call,
                Metadata headers,
                ServerCallHandler<ReqT, RespT> next) {
              String auth = headers.get(AUTHORIZATION_KEY);
              if (auth != null) {
                gduGrpcAuthHeaders.add(auth);
              }
              return new SimpleForwardingServerCallListener<ReqT>(next.startCall(call, headers)) {};
            }
          };

      SqlDataServiceGrpc.SqlDataServiceImplBase sqlDataImpl =
          new SqlDataServiceGrpc.SqlDataServiceImplBase() {
            @Override
            public StreamObserver<StreamSqlDataRequest> streamSqlData(
                StreamObserver<StreamSqlDataResponse> responseObserver) {
              return new StreamObserver<StreamSqlDataRequest>() {
                @Override
                public void onNext(StreamSqlDataRequest value) {
                  responseObserver.onError(
                      Status.PERMISSION_DENIED
                          .withDescription("GDU rejected sovereign token after capture")
                          .asRuntimeException());
                }

                @Override
                public void onError(Throwable t) {}

                @Override
                public void onCompleted() {
                  responseObserver.onCompleted();
                }
              };
            }
          };

      this.gduGrpcServer =
          Grpc.newServerBuilderForPort(
                  0, TlsServerCredentials.newBuilder().keyManager(kmf.getKeyManagers()).build())
              .addService(ServerInterceptors.intercept(sqlDataImpl, captureInterceptor))
              .build()
              .start();
    }

    int sovereignAuthPort() {
      return sovereignAuthServer.getAddress().getPort();
    }

    int gduHttpPort() {
      return gduHttpServer.getAddress().getPort();
    }

    int gduGrpcPort() {
      return gduGrpcServer.getPort();
    }

    Path writeImpersonatedAdcJson(String universeDomain) throws IOException {
      String universeField =
          universeDomain != null ? "  \"universe_domain\": \"" + universeDomain + "\",\n" : "";
      String json =
          "{\n"
              + "  \"type\": \"impersonated_service_account\",\n"
              + universeField
              + "  \"service_account_impersonation_url\": \"http://127.0.0.1:"
              + sovereignAuthPort()
              + "/v1/projects/-/serviceAccounts/"
              + TARGET_SA
              + ":generateAccessToken\",\n"
              + "  \"source_credentials\": {\n"
              + "    \"type\": \"authorized_user\",\n"
              + "    \"client_id\": \"test-client-id\",\n"
              + "    \"client_secret\": \"test-client-secret\",\n"
              + "    \"refresh_token\": \"test-refresh-token\",\n"
              + "    \"token_uri\": \"http://127.0.0.1:"
              + sovereignAuthPort()
              + "/token\"\n"
              + "  }\n"
              + "}\n";
      Path file = tempDir.resolve("adc_" + System.nanoTime() + ".json");
      Files.write(file, json.getBytes(StandardCharsets.UTF_8));
      return file;
    }

    private void handleOAuthToken(HttpExchange exchange) throws IOException {
      readAll(exchange.getRequestBody());
      oauthTokenHits.incrementAndGet();
      writeJson(
          exchange,
          200,
          "{\"access_token\":\""
              + SOURCE_OAUTH_TOKEN
              + "\",\"expires_in\":3600,\"token_type\":\"Bearer\"}");
    }

    private void handleIamCredentials(HttpExchange exchange) throws IOException {
      String body = readAll(exchange.getRequestBody());
      String auth = exchange.getRequestHeaders().getFirst("Authorization");
      if (!("Bearer " + SOURCE_OAUTH_TOKEN).equals(auth)) {
        writeJson(exchange, 401, "{\"error\":\"missing sovereign source token\"}");
        return;
      }
      String path = exchange.getRequestURI().getPath();
      if (path.endsWith(":generateAccessToken")) {
        iamGenerateAccessTokenHits.incrementAndGet();
        String minted =
            body.contains("sqlservice.login")
                ? LIVE_SOVEREIGN_LOGIN_TOKEN
                : LIVE_SOVEREIGN_ADMIN_TOKEN;
        writeJson(
            exchange,
            200,
            "{\"accessToken\":\"" + minted + "\",\"expireTime\":\"2099-01-01T00:00:00Z\"}");
        return;
      }
      writeJson(exchange, 404, "{\"error\":\"not found\"}");
    }

    private void handleGduSqlAdmin(HttpExchange exchange) throws IOException {
      readAll(exchange.getRequestBody());
      String auth = exchange.getRequestHeaders().getFirst("Authorization");
      if (auth != null) {
        gduHttpAuthHeaders.add(auth);
      }
      writeJson(
          exchange,
          403,
          "{\"error\":{\"code\":403,\"message\":\"GDU rejected sovereign token after capture\"}}");
    }

    private static String readAll(InputStream in) throws IOException {
      byte[] buf = readBytes(in);
      if (buf.length >= 2 && (buf[0] & 0xff) == 0x1f && (buf[1] & 0xff) == 0x8b) {
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(buf))) {
          buf = readBytes(gz);
        }
      }
      return new String(buf, StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(InputStream in) throws IOException {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] chunk = new byte[4096];
      int n;
      while ((n = in.read(chunk)) != -1) {
        out.write(chunk, 0, n);
      }
      return out.toByteArray();
    }

    private static void writeJson(HttpExchange exchange, int code, String payload)
        throws IOException {
      byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(code, bytes.length);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(bytes);
      }
    }

    @Override
    public void close() throws IOException {
      sovereignAuthServer.stop(0);
      gduHttpServer.stop(0);
      gduGrpcServer.shutdownNow();
      httpExecutor.shutdownNow();
      try (Stream<Path> walk = Files.walk(tempDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }
}
