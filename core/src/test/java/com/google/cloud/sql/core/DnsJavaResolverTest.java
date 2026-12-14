/*
 * Copyright 2025 Google LLC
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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import javax.naming.NameNotFoundException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Name;
import org.xbill.DNS.Record;
import org.xbill.DNS.TXTRecord;
import org.xbill.DNS.TextParseException;

@RunWith(JUnit4.class)
public class DnsJavaResolverTest {

  private static final String VALID_DOMAIN_NAME = "valid-san-test.csqlconnectortest.com";
  private static final String MULTI_STRING_RECORD_DOMAIN_NAME =
      "test-multi-string-txt-record.csqlconnectortest.com";
  private static final String VALID_DOMAIN_NAME_DATA =
      "cloud-sql-connector-testing:us-central1:postgres-customer-cas-test";
  private static final String INVALID_DOMAIN_NAME = "not-a-real-domain.com";

  @Test
  public void testResolveTxt_validDomainName() throws NameNotFoundException {
    DnsJavaResolver resolver = new DnsJavaResolver();
    Collection<String> records = resolver.resolveTxt(VALID_DOMAIN_NAME);
    assertThat(records).isNotEmpty();

    // Check that the record contains the expected IP address.
    assertThat(records).contains(VALID_DOMAIN_NAME_DATA);
  }

  @Test
  public void testResolveTxt_multiStringRecord() throws NameNotFoundException {
    DnsJavaResolver resolver = new DnsJavaResolver();
    Collection<String> records = resolver.resolveTxt(MULTI_STRING_RECORD_DOMAIN_NAME);
    assertThat(records).isNotEmpty();
    assertThat(records).containsExactly("string1", "string2");
  }

  @Test
  public void testResolveTxt_notFound() {
    DnsJavaResolver resolver = new DnsJavaResolver();
    assertThrows(NameNotFoundException.class, () -> resolver.resolveTxt(INVALID_DOMAIN_NAME));
  }

  @Test
  public void testDnsJavaResolver_invalidDnsServer() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class, () -> new DnsJavaResolver("not-a-real-dns-server", 53));
    assertThat(ex).hasMessageThat().contains("Unknown DNS server host");
  }

  @Test
  public void testDnsNameTrailingDot_honorsAbsoluteVsRelative() throws TextParseException {
    // dnsjava's new Lookup(domainName, type) parses domainName via Name.fromString(domainName):
    // a trailing dot produces an absolute Name (skips searchPath), while no trailing dot produces
    // a relative Name (allows configured search domains).
    Name withoutDot = Name.fromString("write.cluster.global.sql-psc.goog");
    assertThat(withoutDot.isAbsolute()).isFalse();

    Name withDot = Name.fromString("db.example.com.");
    assertThat(withDot.isAbsolute()).isTrue();
    assertThat(withDot.toString()).isEqualTo("db.example.com.");
  }

  @Test
  public void testExtractTxtStrings_joinsMultiStringChunksPerRecord() throws TextParseException {
    Name owner = Name.fromString("db.example.com.");
    Record[] records =
        new Record[] {
          new TXTRecord(
              owner, DClass.IN, 60, Arrays.asList("my-project:", "my-region:my-instance")),
          new TXTRecord(owner, DClass.IN, 60, Arrays.asList("v=spf1 ", "include:_spf.google.com")),
        };
    List<String> extracted = DnsJavaResolver.extractTxtStrings(records);
    assertThat(extracted)
        .containsExactly("my-project:my-region:my-instance", "v=spf1 include:_spf.google.com")
        .inOrder();
  }

  @Test
  public void testDnsJavaResolver_validDnsServer() throws NameNotFoundException {
    // Use a public DNS server to resolve a real domain.
    // Note: "8.8.8.8" is Google's public DNS Server
    DnsJavaResolver resolver = new DnsJavaResolver("8.8.8.8", 53);
    Collection<String> records = resolver.resolveTxt(VALID_DOMAIN_NAME);
    assertThat(records).isNotEmpty();
    assertThat(records).contains(VALID_DOMAIN_NAME_DATA);
  }
}
