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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.cloud.sql.SecurityProviderLibrary;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.BeforeClass;
import org.junit.Test;

public class InstanceCheckingTrustMangerWarningTest {

  private static TestCertificateGenerator generator;

  @BeforeClass
  public static void beforeClass() {
    generator = new TestCertificateGenerator();
  }

  private InstanceCheckingTrustManger newTrustManager(
      String icn,
      String domainName,
      String metadataDnsName,
      List<String> metadataDnsNames,
      boolean cas,
      String databaseVersion,
      List<String> warnings)
      throws Exception {
    List<Certificate> caCerts =
        cas
            ? new ArrayList<Certificate>(
                Arrays.asList(generator.getCasServerCertificateChain())
                    .subList(1, generator.getCasServerCertificateChain().length))
            : Collections.<Certificate>singletonList(generator.getServerCaCert());
    InstanceMetadata metadata =
        new InstanceMetadata(
            new CloudSqlInstanceName(icn, domainName),
            Collections.emptyMap(),
            caCerts,
            cas,
            metadataDnsName,
            metadataDnsNames,
            false,
            null,
            databaseVersion);
    InstanceCheckingTrustManagerFactory factory =
        InstanceCheckingTrustManagerFactory.newInstance(
            metadata,
            false,
            (domain, inst) ->
                warnings.add(InstanceCheckingTrustManger.formatCnFallbackWarning(domain, inst)));
    return (InstanceCheckingTrustManger) factory.getTrustManagers()[0];
  }

  @Test
  public void testWarnsOnUnauthorizedCustomTxtFallbackForLegacyInternalCa() throws Exception {
    List<String> warnings = new ArrayList<>();
    X509Certificate[] serverCert =
        generator.createServerCertificate("myProject:myInstance", null, false);
    InstanceCheckingTrustManger tm =
        newTrustManager(
            "myProject:myRegion:myInstance",
            "custom.example.com",
            "inst.myRegion.sql.goog",
            Collections.singletonList("inst.myRegion.sql.goog"),
            false,
            "",
            warnings);

    tm.checkServerTrusted(serverCert, "UNKNOWN");

    assertEquals(1, warnings.size());
    assertTrue(warnings.get(0).contains("Insecure DNS configuration"));
    assertTrue(warnings.get(0).contains("custom.example.com"));
    assertTrue(warnings.get(0).contains("myProject:myRegion:myInstance"));
    assertTrue(warnings.get(0).contains("CUSTOMER_MANAGED_CAS_CA"));
  }

  @Test
  public void testWarnsOnAuthorizedDomainMissingSanFallback() throws Exception {
    List<String> warnings = new ArrayList<>();
    X509Certificate[] serverCert =
        generator.createServerCertificate(
            "myProject:myInstance", "other.us-central1.sql.goog", false);
    InstanceCheckingTrustManger tm =
        newTrustManager(
            "myProject:myRegion:myInstance",
            "instance-a.us-central1.sql-psa.goog",
            "instance-a.us-central1.sql-psa.goog.",
            Collections.singletonList("instance-a.us-central1.sql-psa.goog."),
            false,
            "",
            warnings);

    tm.checkServerTrusted(serverCert, "UNKNOWN");

    assertEquals(1, warnings.size());
    assertTrue(warnings.get(0).contains("instance-a.us-central1.sql-psa.goog"));
  }

  @Test
  public void testDoesNotWarnWhenAuthorizedDomainMatchesSan() throws Exception {
    List<String> warnings = new ArrayList<>();
    X509Certificate[] serverCert =
        generator.createServerCertificate("myProject:myInstance", "custom.example.com", true);
    InstanceCheckingTrustManger tm =
        newTrustManager(
            "myProject:myRegion:myInstance",
            "custom.example.com",
            "custom.example.com",
            Collections.singletonList("custom.example.com"),
            true,
            "",
            warnings);

    tm.checkServerTrusted(serverCert, "UNKNOWN");

    assertTrue(warnings.isEmpty());
  }

  @Test
  public void testDoesNotWarnForPlainInstanceConnectionNameFallback() throws Exception {
    List<String> warnings = new ArrayList<>();
    X509Certificate[] serverCert =
        generator.createServerCertificate("myProject:myInstance", null, false);
    InstanceCheckingTrustManger tm =
        newTrustManager(
            "myProject:myRegion:myInstance",
            null,
            "inst.myRegion.sql.goog",
            Collections.singletonList("inst.myRegion.sql.goog"),
            false,
            "",
            warnings);

    tm.checkServerTrusted(serverCert, "UNKNOWN");

    assertTrue(warnings.isEmpty());
  }

  @Test
  public void testDoesNotWarnWhenValidationFails() throws Exception {
    List<String> warnings = new ArrayList<>();
    X509Certificate[] casCert =
        generator.createServerCertificate("myProject:myInstance", "custom.example.com", true);
    InstanceCheckingTrustManger casTm =
        newTrustManager(
            "myProject:myRegion:myInstance",
            "custom.example.com",
            "inst.myRegion.sql.goog",
            Collections.singletonList("inst.myRegion.sql.goog"),
            true,
            "",
            warnings);
    assertThrows(CertificateException.class, () -> casTm.checkServerTrusted(casCert, "UNKNOWN"));

    X509Certificate[] legacyCert =
        generator.createServerCertificate("myProject:myInstance", null, false);
    InstanceCheckingTrustManger googTm =
        newTrustManager(
            "myProject:myRegion:myInstance",
            "write.cluster-a.global.sql-psc.goog",
            "inst.myRegion.sql.goog",
            Collections.singletonList("inst.myRegion.sql.goog"),
            false,
            "",
            warnings);
    assertThrows(
        CertificateException.class, () -> googTm.checkServerTrusted(legacyCert, "UNKNOWN"));

    InstanceCheckingTrustManger sqlServerTm =
        newTrustManager(
            "myProject:myRegion:myInstance",
            "primary.grp.proj.global.sql-psa.goog",
            null,
            Collections.emptyList(),
            false,
            "SQLSERVER_2022_ENTERPRISE",
            warnings);
    assertThrows(
        CertificateException.class, () -> sqlServerTm.checkServerTrusted(legacyCert, "UNKNOWN"));

    X509Certificate[] badCnCert =
        generator.createServerCertificate("otherProject:otherInstance", null, false);
    InstanceCheckingTrustManger badCnTm =
        newTrustManager(
            "myProject:myRegion:myInstance",
            "custom.example.com",
            "inst.myRegion.sql.goog",
            Collections.singletonList("inst.myRegion.sql.goog"),
            false,
            "",
            warnings);
    assertThrows(
        CertificateException.class, () -> badCnTm.checkServerTrusted(badCnCert, "UNKNOWN"));

    X509Certificate[] casCnOnlyCert =
        generator.createServerCertificate("myProject:myInstance", null, true);
    InstanceCheckingTrustManger casNoDnsTm =
        newTrustManager(
            "myProject:myRegion:myInstance",
            null,
            null,
            Collections.emptyList(),
            true,
            "",
            warnings);
    CertificateException noDnsEx =
        assertThrows(
            CertificateException.class,
            () -> casNoDnsTm.checkServerTrusted(casCnOnlyCert, "UNKNOWN"));
    assertTrue(noDnsEx.getMessage().contains("Instance metadata has no DNS name"));

    assertTrue(warnings.isEmpty());
  }

  @Test
  public void testRepositoryDeduplicatesWarningsPerNormalizedDomainAndInstance() {
    List<String> recorded = new ArrayList<>();
    DefaultConnectionInfoRepository repo =
        new DefaultConnectionInfoRepository(
            null, SecurityProviderLibrary.JDK, (domain, inst) -> recorded.add(domain + "|" + inst));

    repo.warnCnFallbackOnce("custom.example.com", "proj:reg:inst1");
    repo.warnCnFallbackOnce("CUSTOM.EXAMPLE.COM.", "proj:reg:inst1");
    repo.warnCnFallbackOnce("custom.example.com", "proj:reg:inst2");
    repo.warnCnFallbackOnce("other.example.com", "proj:reg:inst1");

    assertEquals(3, recorded.size());
    assertEquals("custom.example.com|proj:reg:inst1", recorded.get(0));
    assertEquals("custom.example.com|proj:reg:inst2", recorded.get(1));
    assertEquals("other.example.com|proj:reg:inst1", recorded.get(2));

    // A separate repository (separate Connector) tracks its own deduplication state.
    List<String> recorded2 = new ArrayList<>();
    DefaultConnectionInfoRepository repo2 =
        new DefaultConnectionInfoRepository(
            null,
            SecurityProviderLibrary.JDK,
            (domain, inst) -> recorded2.add(domain + "|" + inst));
    repo2.warnCnFallbackOnce("custom.example.com", "proj:reg:inst1");
    assertEquals(1, recorded2.size());
  }
}
