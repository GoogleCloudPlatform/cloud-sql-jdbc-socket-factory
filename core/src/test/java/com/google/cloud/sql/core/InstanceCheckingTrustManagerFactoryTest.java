/*
 * Copyright 2025 Google LLC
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

import static org.junit.Assert.assertThrows;

import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

@RunWith(Parameterized.class)
public class InstanceCheckingTrustManagerFactoryTest {

  private static TestCertificateGenerator generator;
  private final TestCase tc;

  @BeforeClass
  public static void beforeClass() {
    generator = new TestCertificateGenerator();
  }

  public InstanceCheckingTrustManagerFactoryTest(TestCase tc) {
    this.tc = tc;
  }

  @Test
  public void testValidateCertificate() throws Exception {

    List<Certificate> caCerts;
    X509Certificate[] serverCert;
    if (tc.cas) {
      caCerts = Arrays.asList(generator.getCasServerCertificateChain());
      caCerts = caCerts.subList(1, caCerts.size());
      serverCert = generator.createServerCertificate(tc.cn, tc.san, true);
    } else {
      caCerts = Collections.singletonList(generator.getServerCaCert());
      serverCert = generator.createServerCertificate(tc.cn, tc.san, false);
    }

    InstanceMetadata instanceMetadata =
        new InstanceMetadata(
            new CloudSqlInstanceName(tc.icn, tc.serverName),
            Collections.emptyMap(),
            caCerts,
            tc.cas,
            tc.metadataDnsName,
            tc.metadataDnsNames,
            false,
            null,
            tc.databaseVersion);

    InstanceCheckingTrustManagerFactory f =
        InstanceCheckingTrustManagerFactory.newInstance(instanceMetadata, false);
    InstanceCheckingTrustManger tm = (InstanceCheckingTrustManger) f.getTrustManagers()[0];

    if (tc.valid) {
      tm.checkServerTrusted(serverCert, "UNKNOWN");
    } else {
      assertThrows(
          CertificateException.class,
          () -> {
            tm.checkServerTrusted(serverCert, "UNKNOWN");
          });
    }
  }

  @Parameters(name = "{index}: {0}")
  public static List<TestCase> testCases() {
    List<TestCase> cases =
        Arrays.asList(
            new TestCase(
                "cn no match",
                null,
                null,
                Collections.emptyList(),
                "myProject:myRegion:badInstance",
                "myProject:myInstance",
                null,
                false,
                false),
            new TestCase(
                "cn empty",
                null,
                null,
                Collections.emptyList(),
                "myProject:myRegion:myInstance",
                "db.example.com",
                null,
                false,
                false),
            new TestCase(
                "san match",
                "db.example.com",
                "db.example.com",
                Collections.singletonList("db.example.com"),
                "myProject:myRegion:myInstance",
                null,
                "db.example.com",
                true,
                false),
            new TestCase(
                "san match against secondary entry in metadata dnsNames",
                "custom.example.com",
                "abc123.us-central1.sql.goog",
                Arrays.asList("abc123.us-central1.sql.goog", "custom.example.com"),
                "myProject:myRegion:myInstance",
                null,
                "custom.example.com",
                true,
                false),
            new TestCase(
                "san no match",
                "bad.example.com",
                "db.example.com",
                Collections.singletonList("db.example.com"),
                "myProject:myRegion:myInstance",
                null,
                "db.example.com",
                false,
                false),
            new TestCase(
                "san empty match",
                "empty.example.com",
                "empty.example.com",
                Collections.singletonList("empty.example.com"),
                "myProject:myRegion:myInstance",
                "",
                null,
                false,
                false),
            new TestCase(
                "san match with cn present",
                "db.example.com",
                "db.example.com",
                Collections.singletonList("db.example.com"),
                "myProject:myRegion:myInstance",
                "myProject:myInstance",
                "db.example.com",
                true,
                false),
            new TestCase(
                "san no match fallback to cn and fail",
                "db.example.com",
                "db.example.com",
                Collections.singletonList("db.example.com"),
                "myProject:myRegion:badInstance",
                "other.example.com",
                "myProject:myInstance",
                false,
                false),
            new TestCase(
                "dotless config domain matches trailing-dot metadata and san",
                "abc123.us-central1.sql.goog",
                "abc123.us-central1.sql.goog.",
                Collections.singletonList("abc123.us-central1.sql.goog."),
                "myProject:myRegion:myInstance",
                "wrongProject:wrongInstance",
                "abc123.us-central1.sql.goog.",
                true,
                false),
            new TestCase(
                "trailing-dot config domain matches dotless metadata and san",
                "abc123.us-central1.sql.goog.",
                "abc123.us-central1.sql.goog",
                Collections.singletonList("abc123.us-central1.sql.goog"),
                "myProject:myRegion:myInstance",
                "wrongProject:wrongInstance",
                "abc123.us-central1.sql.goog",
                true,
                false),
            new TestCase(
                "case-insensitive config domain matches trailing-dot metadata and san",
                "abc123.us-central1.sql.goog",
                "ABC123.US-CENTRAL1.SQL.GOOG.",
                Collections.singletonList("ABC123.US-CENTRAL1.SQL.GOOG."),
                "myProject:myRegion:myInstance",
                "wrongProject:wrongInstance",
                "ABC123.US-CENTRAL1.SQL.GOOG.",
                true,
                false),
            new TestCase(
                "dotless metadata dnsName matches trailing-dot san without cn fallback",
                null,
                "abc123.us-central1.sql.goog",
                Collections.singletonList("abc123.us-central1.sql.goog"),
                "myProject:myRegion:myInstance",
                "wrongProject:wrongInstance",
                "abc123.us-central1.sql.goog.",
                true,
                false),
            new TestCase(
                "trailing-dot metadata dnsName matches dotless san without cn fallback",
                null,
                "abc123.us-central1.sql.goog.",
                Collections.singletonList("abc123.us-central1.sql.goog."),
                "myProject:myRegion:myInstance",
                "wrongProject:wrongInstance",
                "abc123.us-central1.sql.goog",
                true,
                false),
            new TestCase(
                "double trailing-dot san does not match dotless config domain",
                "abc123.us-central1.sql.goog",
                "abc123.us-central1.sql.goog",
                Collections.singletonList("abc123.us-central1.sql.goog"),
                "myProject:myRegion:myInstance",
                "wrongProject:wrongInstance",
                "abc123.us-central1.sql.goog..",
                false,
                false),
            new TestCase(
                "single-dot metadata dnsName fails closed without cn fallback",
                null,
                ".",
                Collections.singletonList("."),
                "myProject:myRegion:myInstance",
                "myProject:myInstance",
                ".",
                false,
                false));
    List<TestCase> allCases = new ArrayList<>(cases);
    for (TestCase tc : cases) {
      allCases.add(tc.withCas(true));
    }
    // CN fallback applies only to legacy internal CA certificates, never CAS-managed certificates.
    allCases.add(
        new TestCase(
            "cn match",
            null,
            null,
            Collections.emptyList(),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            null,
            true,
            false));
    allCases.add(
        new TestCase(
            "null metadata dnsName rejected under cas despite matching cn",
            null,
            null,
            Collections.emptyList(),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            null,
            false,
            true));
    allCases.add(
        new TestCase(
            "empty metadata dnsName rejected under cas despite matching cn",
            null,
            "",
            Collections.emptyList(),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            null,
            false,
            true));
    allCases.add(
        new TestCase(
            "san no match fallback to cn",
            "db.example.com",
            "db.example.com",
            Collections.singletonList("db.example.com"),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            "other.example.com",
            true,
            false));
    allCases.add(
        new TestCase(
            "domain name san mismatch skips cn fallback under cas",
            "db.example.com",
            "db.example.com",
            Collections.singletonList("db.example.com"),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            "other.example.com",
            false,
            true));
    allCases.add(
        new TestCase(
            "san empty match fallback to cn",
            "db.example.com",
            "db.example.com",
            Collections.singletonList("db.example.com"),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            null,
            true,
            false));
    allCases.add(
        new TestCase(
            "domain name empty san skips cn fallback under cas",
            "db.example.com",
            "db.example.com",
            Collections.singletonList("db.example.com"),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            null,
            false,
            true));
    allCases.add(
        new TestCase(
            "icn san mismatch skips cn fallback under cas",
            null,
            "db.example.com",
            Collections.singletonList("db.example.com"),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            "other.example.com",
            false,
            true));
    allCases.add(
        new TestCase(
            "icn empty san skips cn fallback under cas",
            null,
            "db.example.com",
            Collections.singletonList("db.example.com"),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            null,
            false,
            true));
    // Domain-name authorization cases that depend on CAS vs legacy internal CA mode.
    allCases.add(
        new TestCase(
            "unauthorized domain name with matching san rejected under cas (no cn)",
            "other.example.com",
            "instance-a.us-central1.sql.goog",
            Collections.singletonList("instance-a.us-central1.sql.goog"),
            "myProject:myRegion:instance-a",
            null,
            "other.example.com",
            false,
            true));
    allCases.add(
        new TestCase(
            "unauthorized domain name with matching san and matching cn rejected under cas",
            "other.example.com",
            "instance-a.us-central1.sql.goog",
            Collections.singletonList("instance-a.us-central1.sql.goog"),
            "myProject:myRegion:instance-a",
            "myProject:instance-a",
            "other.example.com",
            false,
            true));
    allCases.add(
        new TestCase(
            "unauthorized domain name with empty metadata dnsNames rejected under cas",
            "other.example.com",
            null,
            Collections.emptyList(),
            "myProject:myRegion:instance-a",
            null,
            "other.example.com",
            false,
            true));
    allCases.add(
        new TestCase(
            "unauthorized domain name under legacy internal ca passes with matching cn",
            "custom-txt.example.com",
            null,
            Collections.emptyList(),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            "custom-txt.example.com",
            true,
            false));
    allCases.add(
        new TestCase(
            "unauthorized domain name under legacy internal ca rejected with mismatched cn despite"
                + " matching san",
            "other.example.com",
            "instance-a.us-central1.sql.goog",
            Collections.singletonList("instance-a.us-central1.sql.goog"),
            "myProject:myRegion:instance-a",
            "myProject:instance-b",
            "other.example.com",
            false,
            false));
    allCases.add(
        new TestCase(
            "unauthorized domain name under legacy internal ca rejected with empty cn despite"
                + " matching san",
            "other.example.com",
            "instance-a.us-central1.sql.goog",
            Collections.singletonList("instance-a.us-central1.sql.goog"),
            "myProject:myRegion:instance-a",
            null,
            "other.example.com",
            false,
            false));
    // TODO: Temporary SQL Server Enterprise Plus globalPrimaryDnsName exception cases.
    allCases.add(
        new TestCase(
            "sqlserver temporary exception allows globalPrimaryDnsName with matching project label"
                + " under cas",
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog",
            "abc123.3dsahufqb8jg4.us-central1.sql-psa.goog.",
            Collections.singletonList("abc123.3dsahufqb8jg4.us-central1.sql-psa.goog."),
            "myProject:myRegion:myInstance",
            null,
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog.",
            true,
            true,
            "SQLSERVER_2022_ENTERPRISE"));
    allCases.add(
        new TestCase(
            "sqlserver temporary exception allows autopush globalPrimaryDnsName with matching"
                + " project label, trailing dot, and case-insensitive san",
            "primary.123456789.3dsahufqb8jg4.global.sql-psa-autopush.goog.",
            "ABC123.3DSAHUFQB8JG4.US-CENTRAL1.SQL-PSA-AUTOPUSH.GOOG.",
            Collections.singletonList("ABC123.3DSAHUFQB8JG4.US-CENTRAL1.SQL-PSA-AUTOPUSH.GOOG."),
            "myProject:myRegion:myInstance",
            null,
            "PRIMARY.123456789.3DSAHUFQB8JG4.GLOBAL.SQL-PSA-AUTOPUSH.GOOG.",
            true,
            true,
            "sqlserver_2022_enterprise"));
    allCases.add(
        new TestCase(
            "sqlserver temporary exception allows matching project label from legacy dnsName",
            "primary.123456789.project-a.global.sql-psa.goog",
            "instance-a.project-a.us-central1.sql.goog",
            Collections.emptyList(),
            "myProject:myRegion:myInstance",
            null,
            "primary.123456789.project-a.global.sql-psa.goog",
            true,
            true,
            "SQLSERVER_2022_ENTERPRISE"));
    allCases.add(
        new TestCase(
            "sqlserver temporary exception rejects mismatched project label under cas",
            "primary.123456789.project-a.global.sql-psa.goog",
            "instance-b.project-b.us-central1.sql-psa.goog",
            Collections.singletonList("instance-b.project-b.us-central1.sql-psa.goog"),
            "myProject:myRegion:myInstance",
            null,
            "primary.123456789.project-a.global.sql-psa.goog",
            false,
            true,
            "SQLSERVER_2022_ENTERPRISE"));
    allCases.add(
        new TestCase(
            "sqlserver temporary exception rejects mismatched project label under legacy internal"
                + " ca",
            "primary.123456789.project-a.global.sql-psa.goog",
            "instance-b.project-b.us-central1.sql-psa.goog",
            Collections.singletonList("instance-b.project-b.us-central1.sql-psa.goog"),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            "primary.123456789.project-a.global.sql-psa.goog",
            false,
            false,
            "SQLSERVER_2022_ENTERPRISE"));
    allCases.add(
        new TestCase(
            "sqlserver temporary exception rejects empty dnsNames under cas",
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog",
            null,
            Collections.emptyList(),
            "myProject:myRegion:myInstance",
            null,
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog.",
            false,
            true,
            "SQLSERVER_2022_ENTERPRISE"));
    allCases.add(
        new TestCase(
            "sqlserver temporary exception allows empty dnsNames under legacy internal ca with"
                + " matching san",
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog",
            null,
            Collections.emptyList(),
            "myProject:myRegion:myInstance",
            null,
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog.",
            true,
            false,
            "SQLSERVER_2022_ENTERPRISE"));
    allCases.add(
        new TestCase(
            "sqlserver temporary exception rejects global-only dnsNames under cas",
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog",
            "instance-a.3dsahufqb8jg4.global.sql-psa.goog",
            Collections.singletonList("instance-a.3dsahufqb8jg4.global.sql-psa.goog"),
            "myProject:myRegion:myInstance",
            null,
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog",
            false,
            true,
            "SQLSERVER_2022_ENTERPRISE"));
    allCases.add(
        new TestCase(
            "sqlserver temporary exception still rejects mismatched server cert san",
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog",
            "abc123.3dsahufqb8jg4.us-central1.sql-psa.goog",
            Collections.singletonList("abc123.3dsahufqb8jg4.us-central1.sql-psa.goog"),
            "myProject:myRegion:myInstance",
            null,
            "primary.999999999.3dsahufqb8jg4.global.sql-psa.goog.",
            false,
            true,
            "SQLSERVER_2022_ENTERPRISE"));
    allCases.add(
        new TestCase(
            "sqlserver custom domain not in metadata still rejected under cas",
            "db.example-customer.com",
            "instance-a.us-central1.sql.goog",
            Collections.singletonList("instance-a.us-central1.sql.goog"),
            "myProject:myRegion:instance-a",
            null,
            "db.example-customer.com",
            false,
            true,
            "SQLSERVER_2022_ENTERPRISE"));
    allCases.add(
        new TestCase(
            "postgres does not get sqlserver globalPrimaryDnsName exception",
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog",
            "abc123.3dsahufqb8jg4.us-central1.sql-psa.goog",
            Collections.singletonList("abc123.3dsahufqb8jg4.us-central1.sql-psa.goog"),
            "myProject:myRegion:myInstance",
            null,
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog.",
            false,
            true,
            "POSTGRES_15"));
    allCases.add(
        new TestCase(
            "mysql does not get sqlserver globalPrimaryDnsName exception",
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog",
            "abc123.3dsahufqb8jg4.us-central1.sql-psa.goog",
            Collections.singletonList("abc123.3dsahufqb8jg4.us-central1.sql-psa.goog"),
            "myProject:myRegion:myInstance",
            null,
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog.",
            false,
            true,
            "MYSQL_8_0"));
    allCases.add(
        new TestCase(
            "sqlserver extra-label prefix on globalPrimaryDnsName rejected under cas",
            "sub.primary.123456789.3dsahufqb8jg4.global.sql-psa.goog",
            "abc123.3dsahufqb8jg4.us-central1.sql-psa.goog",
            Collections.singletonList("abc123.3dsahufqb8jg4.us-central1.sql-psa.goog"),
            "myProject:myRegion:myInstance",
            null,
            "sub.primary.123456789.3dsahufqb8jg4.global.sql-psa.goog",
            false,
            true,
            "SQLSERVER_2022_ENTERPRISE"));
    allCases.add(
        new TestCase(
            "unauthorized google-managed write endpoint rejected under legacy internal ca despite"
                + " matching cn",
            "cluster1.project-a.global.sql-psc.goog",
            "instance-b.project-b.us-central1.sql-psc.goog",
            Collections.singletonList("instance-b.project-b.us-central1.sql-psc.goog"),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            "instance-b.project-b.us-central1.sql-psc.goog",
            false,
            false));
    allCases.add(
        new TestCase(
            "unauthorized google-managed regional dns name rejected under legacy internal ca"
                + " despite matching cn",
            "instance-a.project-a.us-central1.sql-psa.goog",
            "instance-b.project-b.us-central1.sql-psa.goog",
            Collections.singletonList("instance-b.project-b.us-central1.sql-psa.goog"),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            "instance-b.project-b.us-central1.sql-psa.goog",
            false,
            false));
    allCases.add(
        new TestCase(
            "authorized google-managed dns name under legacy internal ca still falls back to"
                + " matching cn when cert lacks san",
            "instance-a.project-a.us-central1.sql-psa.goog",
            "instance-a.project-a.us-central1.sql-psa.goog.",
            Collections.singletonList("instance-a.project-a.us-central1.sql-psa.goog."),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            "uid.myRegion.sql.goog",
            true,
            false));
    allCases.add(
        new TestCase(
            "sqlserver temporary exception under legacy internal ca rejects cn fallback when cert"
                + " lacks globalPrimaryDnsName san",
            "primary.123456789.3dsahufqb8jg4.global.sql-psa.goog",
            null,
            Collections.emptyList(),
            "myProject:myRegion:myInstance",
            "myProject:myInstance",
            "instance-b.us-central1.sql.goog",
            false,
            false,
            "SQLSERVER_2022_ENTERPRISE"));
    return allCases;
  }

  private static class TestCase {
    /** Testcase description. */
    private final String desc;

    /** connector configuration domain name. */
    private final String serverName;
    /** instance metadata primary dnsName. */
    private final String metadataDnsName;
    /** instance metadata authoritative dnsNames list. */
    private final List<String> metadataDnsNames;
    /** connector configuration instance name. */
    private final String icn;

    /** server cert CN field value. */
    private final String cn;

    /** server cert SAN field value. */
    private final String san;

    /** wants validation to succeed. */
    private final boolean valid;

    private final boolean cas;

    private final String databaseVersion;

    private TestCase(
        String desc,
        String serverName,
        String metadataDnsName,
        List<String> metadataDnsNames,
        String icn,
        String cn,
        String san,
        boolean valid,
        boolean cas) {
      this(desc, serverName, metadataDnsName, metadataDnsNames, icn, cn, san, valid, cas, "");
    }

    private TestCase(
        String desc,
        String serverName,
        String metadataDnsName,
        List<String> metadataDnsNames,
        String icn,
        String cn,
        String san,
        boolean valid,
        boolean cas,
        String databaseVersion) {
      this.desc = desc;
      this.serverName = serverName;
      this.metadataDnsName = metadataDnsName;
      this.metadataDnsNames = metadataDnsNames;
      this.icn = icn;
      this.cn = cn;
      this.san = san;
      this.valid = valid;
      this.cas = cas;
      this.databaseVersion = databaseVersion;
    }

    @Override
    public String toString() {
      return desc + (cas ? " (cas)" : " (legacy)");
    }

    private TestCase withCas(boolean cas) {
      return new TestCase(
          this.desc,
          this.serverName,
          this.metadataDnsName,
          this.metadataDnsNames,
          this.icn,
          this.cn,
          this.san,
          this.valid,
          cas,
          this.databaseVersion);
    }
  }
}
