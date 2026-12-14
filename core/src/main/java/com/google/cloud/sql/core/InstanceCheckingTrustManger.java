/*
 * Copyright 2024 Google LLC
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

import com.google.common.base.Strings;
import java.net.Socket;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * InstanceCheckingTrustManger implements custom TLS verification logic to gracefully and securely
 * handle deviations from standard TLS hostname verification in existing Cloud SQL instance server
 * certificates.
 *
 * <p>This is the verification algorithm:
 *
 * <ol>
 *   <li>Verify the server cert CA, using the CA certs from the instance metadata. Reject the
 *       certificate if the CA is invalid. This is delegated to the default JSSE TLS provider.
 *   <li>If the connector was configured with a domain name (or resolved one via DNS), verify that
 *       the domain name appears in the target instance's authoritative Admin API metadata ({@code
 *       dnsNames}, legacy {@code dnsName}, or {@code customSubjectAlternativeNames}). Under shared
 *       CAS CA pools, unverified domain names must not be accepted via SAN matching: reject
 *       immediately for CAS-managed certificates, or fall back strictly to Subject.CN matching for
 *       legacy per-instance internal CA certificates.
 *   <li>Check that the server cert contains a SubjectAlternativeName matching the authorized domain
 *       name in the connector configuration OR the DNS name from the instance metadata.
 *   <li>For legacy internal-CA certificates, if the SubjectAlternativeName does not match, and if
 *       the server cert Subject.CN field is not empty, check that the Subject.CN field contains the
 *       instance name. Reject the certificate if both the SAN check and CN checks fail.
 *       CAS-managed certificates never fall back to Subject.CN matching.
 * </ol>
 *
 * <p>To summarize the deviations from standard TLS hostname verification:
 *
 * <p>Historically, Cloud SQL creates server certificates with the instance name in the Subject.CN
 * field in the format "my-project:my-instance". The connector is expected to check that the
 * instance name that the connector was configured to dial matches the server certificate Subject.CN
 * field. Thus, the Subject.CN field for most Cloud SQL instances does not contain a well-formed DNS
 * Name. This breaks standard TLS hostname verification.
 *
 * <p>Also, there are times when the instance metadata reports that an instance has a DNS name, but
 * that DNS name does not yet appear in the SAN records of the server certificate. The client should
 * fall back to validating the hostname using the instance name in the Subject.CN field.
 */
class InstanceCheckingTrustManger extends X509ExtendedTrustManager {
  // TODO: Remove this temporary pattern once ConnectSettings.dnsNames
  // includes SQL Server Enterprise Plus globalPrimaryDnsName in production.
  private static final Pattern SQL_SERVER_GLOBAL_PRIMARY_DNS_PATTERN =
      Pattern.compile(
          "^primary\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
              + "\\.([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)"
              + "\\.global\\.sql-psa(?:-autopush)?\\.goog$");

  private static final Pattern REGIONAL_CLOUD_SQL_DNS_PATTERN =
      Pattern.compile(
          "^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
              + "\\.([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)"
              + "\\.([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)"
              + "\\.sql(?:-psa|-psc)?(?:-autopush)?\\.goog$");

  // Matches Google-managed Cloud SQL DNS suffixes (*.sql.goog, *.sql-psa.goog, *.sql-psc.goog,
  // *.sql-psa-autopush.goog, etc.). These domains must only be authorized via
  // ConnectSettings.dnsNames/dnsName (never via customSubjectAlternativeNames) and must never
  // fall back to Subject.CN verification when absent from ConnectSettings.
  private static final Pattern GOOGLE_MANAGED_CLOUD_SQL_DNS_PATTERN =
      Pattern.compile("^[^.\\s]+(?:\\.[^.\\s]+)*\\.sql(?:-[a-z0-9-]+)?\\.goog$");

  private static final Logger logger = LoggerFactory.getLogger(InstanceCheckingTrustManger.class);

  private final X509ExtendedTrustManager tm;
  private final InstanceMetadata instanceMetadata;
  private final BiConsumer<String, String> onCnFallback;

  public InstanceCheckingTrustManger(
      InstanceMetadata instanceMetadata, X509ExtendedTrustManager tm) {
    this(instanceMetadata, tm, InstanceCheckingTrustManger::logCnFallbackWarning);
  }

  public InstanceCheckingTrustManger(
      InstanceMetadata instanceMetadata,
      X509ExtendedTrustManager tm,
      BiConsumer<String, String> onCnFallback) {
    this.instanceMetadata = instanceMetadata;
    this.tm = tm;
    this.onCnFallback =
        onCnFallback != null ? onCnFallback : InstanceCheckingTrustManger::logCnFallbackWarning;
  }

  static String formatCnFallbackWarning(String domainName, String instanceConnectionName) {
    return String.format(
        "Insecure DNS configuration for \"%s\" on Cloud SQL instance \"%s\": "
            + "server certificate could not verify the configured hostname and fell back to"
            + " Subject CN. To secure this connection, configure a custom SAN using"
            + " CUSTOMER_MANAGED_CAS_CA or connect using an instance connection name or"
            + " Google-managed DNS name.",
        domainName, instanceConnectionName);
  }

  static void logCnFallbackWarning(String domainName, String instanceConnectionName) {
    logger.warn(formatCnFallbackWarning(domainName, instanceConnectionName));
  }

  static String normalizeDnsName(String name) {
    String stripped = stripTrailingDot(name);
    return stripped == null ? "" : stripped.toLowerCase(Locale.ROOT);
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
      throws CertificateException {
    tm.checkClientTrusted(chain, authType, socket);
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
      throws CertificateException {
    tm.checkClientTrusted(chain, authType, engine);
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String authType)
      throws CertificateException {
    tm.checkClientTrusted(chain, authType);
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
      throws CertificateException {
    tm.checkServerTrusted(chain, authType, socket);
    checkCertificateChain(chain);
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
      throws CertificateException {
    tm.checkServerTrusted(chain, authType, engine);
    checkCertificateChain(chain);
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String authType)
      throws CertificateException {
    tm.checkServerTrusted(chain, authType);
    checkCertificateChain(chain);
  }

  private void checkCertificateChain(X509Certificate[] chain) throws CertificateException {
    if (chain.length == 0) {
      throw new CertificateException("No server certificates in chain");
    }
    if (chain[0].getSubjectX500Principal() == null) {
      throw new CertificateException("Subject is missing");
    }

    final String domainName = instanceMetadata.getInstanceName().getDomainName();
    final boolean isCas = instanceMetadata.isCasManagedCertificate();
    if (!Strings.isNullOrEmpty(domainName)) {
      // If the connector is configured using a DNS name, verify that it appears in the target
      // instance's authoritative Admin API metadata (dnsNames, legacy dnsName, or non-Google
      // customSubjectAlternativeNames) before accepting a SAN match. This prevents cross-instance
      // impersonation under shared CAS CA pools and write-endpoint CNAME DNS poisoning against
      // legacy internal-CA instances.
      boolean authorized = isAuthorizedDomainName(domainName);
      boolean tempSqlServerException =
          !authorized && isTemporarySqlServerGlobalPrimaryException(domainName);
      if (!authorized && !tempSqlServerException) {
        if (isCas || isGoogleManagedCloudSqlDomain(domainName)) {
          throw new CertificateException(
              "Server certificate does not contain expected name '"
                  + domainName
                  + "' (not in authorized DNS names) for Cloud SQL instance "
                  + instanceMetadata.getInstanceName());
        }
        try {
          checkCn(chain);
          onCnFallback.accept(domainName, instanceMetadata.getInstanceName().getConnectionName());
          return;
        } catch (CertificateException e) {
          throw new CertificateException(
              "Server certificate does not contain expected name '"
                  + domainName
                  + "' (not in authorized DNS names) for Cloud SQL instance "
                  + instanceMetadata.getInstanceName(),
              e);
        }
      }
      checkSan(
          domainName,
          chain,
          /* allowCnFallback= */ !tempSqlServerException && !isCas,
          /* warnOnCnFallback= */ true);
    } else if (!Strings.isNullOrEmpty(instanceMetadata.getDnsName())) {
      // If the connector is configured with an instance name, validate the DNS name from
      // the instance metadata.
      checkSan(
          instanceMetadata.getDnsName(),
          chain,
          /* allowCnFallback= */ !isCas,
          /* warnOnCnFallback= */ false);
    } else if (isCas) {
      throw new CertificateException(
          "Instance metadata has no DNS name for Cloud SQL instance "
              + instanceMetadata.getInstanceName());
    } else {
      // If the instance metadata does not contain a domain name, and the connector was not
      // configured with a domain name, use legacy CN validation.
      checkCn(chain);
    }
  }

  private boolean isAuthorizedDomainName(String domainName) {
    return isAuthorizedDomainName(
        domainName, instanceMetadata.getDnsNames(), instanceMetadata.getDnsName());
  }

  static boolean isAuthorizedDomainName(
      String domainName, List<String> allowedDnsNames, String legacyDnsName) {
    String normalizedDomain = stripTrailingDot(domainName);
    if (Strings.isNullOrEmpty(normalizedDomain)) {
      return false;
    }
    if (allowedDnsNames != null) {
      for (String allowed : allowedDnsNames) {
        String normalizedAllowed = stripTrailingDot(allowed);
        if (!Strings.isNullOrEmpty(normalizedAllowed)
            && normalizedAllowed.equalsIgnoreCase(normalizedDomain)) {
          return true;
        }
      }
    }
    String metadataDnsName = stripTrailingDot(legacyDnsName);
    return !Strings.isNullOrEmpty(metadataDnsName)
        && metadataDnsName.equalsIgnoreCase(normalizedDomain);
  }

  /**
   * Temporary exception allowing SQL Server Enterprise Plus PSA globalPrimaryDnsName write
   * endpoints before ConnectSettings.dnsNames includes them in production, scoped to the target
   * instance's project label from its regional Google-managed DNS names.
   *
   * <p>TODO: Remove this temporary exception once ConnectSettings.dnsNames includes
   * globalPrimaryDnsName in production.
   */
  private boolean isTemporarySqlServerGlobalPrimaryException(String domainName) {
    String dbVersion = instanceMetadata.getDatabaseVersion();
    if (Strings.isNullOrEmpty(dbVersion)
        || !dbVersion.toUpperCase(Locale.ROOT).startsWith("SQLSERVER")) {
      return false;
    }
    String normalizedDomain = normalizeDnsName(domainName);
    if (normalizedDomain.isEmpty()) {
      return false;
    }
    Matcher domainMatcher = SQL_SERVER_GLOBAL_PRIMARY_DNS_PATTERN.matcher(normalizedDomain);
    if (!domainMatcher.matches()) {
      return false;
    }
    String expectedProjectLabel = domainMatcher.group(1);

    List<String> candidates = new ArrayList<>();
    if (instanceMetadata.getDnsNames() != null) {
      candidates.addAll(instanceMetadata.getDnsNames());
    }
    if (!Strings.isNullOrEmpty(instanceMetadata.getDnsName())) {
      candidates.add(instanceMetadata.getDnsName());
    }

    boolean hasRegionalDnsName = false;
    for (String candidate : candidates) {
      String normalizedCandidate = normalizeDnsName(candidate);
      if (normalizedCandidate.isEmpty()) {
        continue;
      }
      Matcher regionalMatcher = REGIONAL_CLOUD_SQL_DNS_PATTERN.matcher(normalizedCandidate);
      if (!regionalMatcher.matches()) {
        continue;
      }
      String region = regionalMatcher.group(2);
      if ("global".equals(region)) {
        continue;
      }
      hasRegionalDnsName = true;
      if (expectedProjectLabel.equals(regionalMatcher.group(1))) {
        return true;
      }
    }
    if (hasRegionalDnsName) {
      return false;
    }
    return !instanceMetadata.isCasManagedCertificate();
  }

  static boolean isGoogleManagedCloudSqlDomain(String domainName) {
    String normalizedDomain = stripTrailingDot(domainName);
    if (Strings.isNullOrEmpty(normalizedDomain)) {
      return false;
    }
    return GOOGLE_MANAGED_CLOUD_SQL_DNS_PATTERN
        .matcher(normalizedDomain.toLowerCase(Locale.ROOT))
        .matches();
  }

  private void checkSan(
      String dns, X509Certificate[] chain, boolean allowCnFallback, boolean warnOnCnFallback)
      throws CertificateException {
    String normalizedDns = stripTrailingDot(dns);
    if (Strings.isNullOrEmpty(normalizedDns)) {
      throw new CertificateException(
          "Instance metadata for " + instanceMetadata.getInstanceName() + " has an empty dnsName");
    }

    List<String> sans = getSans(chain[0]);
    for (String san : sans) {
      String normalizedSan = stripTrailingDot(san);
      if (!Strings.isNullOrEmpty(normalizedSan) && normalizedSan.equalsIgnoreCase(normalizedDns)) {
        return;
      }
    }
    if (!allowCnFallback) {
      throw new CertificateException(
          "Server certificate does not contain expected name '"
              + dns
              + "' for Cloud SQL instance "
              + instanceMetadata.getInstanceName());
    }
    try {
      checkCn(chain);
      if (warnOnCnFallback) {
        onCnFallback.accept(dns, instanceMetadata.getInstanceName().getConnectionName());
      }
    } catch (CertificateException e) {
      throw new CertificateException(
          "Server certificate does not contain expected name '"
              + dns
              + "' for Cloud SQL instance "
              + instanceMetadata.getInstanceName());
    }
  }

  private static String stripTrailingDot(String name) {
    if (name != null && name.endsWith(".")) {
      return name.substring(0, name.length() - 1);
    }
    return name;
  }

  private List<String> getSans(X509Certificate cert) throws CertificateException {
    ArrayList<String> names = new ArrayList<>();

    Collection<List<?>> sanAsn1Field = cert.getSubjectAlternativeNames();
    if (sanAsn1Field == null) {
      return names;
    }

    for (List<?> item : sanAsn1Field) {
      Integer type = (Integer) item.get(0);
      // RFC 5280 section 4.2.1.6.  "Subject Alternative Name"
      // describes the structure of subjectAlternativeName record.
      //   type == 0 means this contains an "otherName"
      //   type == 2 means this contains a "dNSName"
      if (type == 0 || type == 2) {
        Object value = item.get(1);
        if (value instanceof byte[]) {
          // This would only happen if the customer provided a non-standard JSSE encryption
          // provider. The standard JSSE providers all return a list of Strings for the SAN.
          // To handle this case, the project would need to add the BouncyCastle crypto library
          // as a dependency, and follow the example to decode an ASN1 SAN data structure:
          // https://stackoverflow.com/questions/30993879/retrieve-subject-alternative-names-of-x-509-certificate-in-java
          throw new UnsupportedOperationException(
              "Server certificate SAN field cannot be decoded.");
        } else if (value instanceof String) {
          names.add((String) value);
        }
      }
    }
    return names;
  }

  private void checkCn(X509Certificate[] chain) throws CertificateException {

    String cn = null;

    try {
      String subject = chain[0].getSubjectX500Principal().getName();
      LdapName subjectName = new LdapName(subject);
      for (Rdn rdn : subjectName.getRdns()) {
        if ("CN".equals(rdn.getType())) {
          cn = (String) rdn.getValue();
        }
      }
    } catch (InvalidNameException e) {
      throw new CertificateException("Exception parsing the server certificate subject field", e);
    }

    if (cn == null) {
      throw new CertificateException("Server certificate subject does not contain a value for CN");
    }

    // parse CN from subject. CN always comes last in the list.
    String instName =
        this.instanceMetadata.getInstanceName().getProjectId()
            + ":"
            + this.instanceMetadata.getInstanceName().getInstanceId();
    if (!instName.equals(cn)) {
      throw new CertificateException(
          "Server certificate CN does not match instance name. Server certificate CN="
              + cn
              + " Expected instance name: "
              + instName);
    }
  }

  @Override
  public X509Certificate[] getAcceptedIssuers() {
    return tm.getAcceptedIssuers();
  }
}
