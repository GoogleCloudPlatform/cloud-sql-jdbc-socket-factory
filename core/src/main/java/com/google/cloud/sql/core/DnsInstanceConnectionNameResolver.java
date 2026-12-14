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

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import javax.naming.NameNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An implementation of InstanceConnectionNameResolver that uses DNS TXT records to resolve an
 * instance name from a domain name.
 */
class DnsInstanceConnectionNameResolver implements InstanceConnectionNameResolver {
  private static final Logger logger =
      LoggerFactory.getLogger(DnsInstanceConnectionNameResolver.class);

  private final DnsResolver dnsResolver;
  private final ConnectionInfoRepository connectionInfoRepository;

  public DnsInstanceConnectionNameResolver(
      DnsResolver dnsResolver, ConnectionInfoRepository connectionInfoRepository) {
    this.dnsResolver = dnsResolver;
    this.connectionInfoRepository = connectionInfoRepository;
  }

  @Override
  public CloudSqlInstanceName resolve(final String name) {
    if (CloudSqlInstanceName.isValidInstanceName(name)) {
      // name contains a well-formed instance name.
      return new CloudSqlInstanceName(name);
    }

    String cleanName = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
    Matcher pscDnsMatcher =
        CloudSqlInstanceName.INSTANCE_DNS_NAME_PATTERN.matcher(cleanName.toLowerCase());
    if (pscDnsMatcher.matches() && !pscDnsMatcher.group(3).equals("global")) {
      String region = pscDnsMatcher.group(3);
      String dnsNameWithDot = cleanName.endsWith(".") ? cleanName : cleanName + ".";
      try {
        String connectionName =
            connectionInfoRepository.resolveConnectionName(region, dnsNameWithDot);
        return new CloudSqlInstanceName(connectionName, cleanName);
      } catch (Exception ex) {
        throw new IllegalArgumentException("Failed to resolve PSC DNS name: " + cleanName, ex);
      }
    }

    if (CloudSqlInstanceName.isValidDomain(name)) {
      // name contains a well-formed domain name.
      return resolveDomainName(name);
    }

    // name is not well-formed, and therefore cannot be resolved.
    throw new IllegalArgumentException(
        String.format(
            "Unable to resolve database instance for \"%s\". It should be a "
                + "well-formed instance name or domain name.",
            name));
  }

  private CloudSqlInstanceName resolveDomainName(String name) {
    String current = name;
    Set<String> visited = new HashSet<>();

    for (int depth = 0; depth < 10; depth++) {
      String cleanCurrent =
          current.endsWith(".") ? current.substring(0, current.length() - 1) : current;
      if (!visited.add(cleanCurrent.toLowerCase(Locale.ROOT))) {
        throw new IllegalArgumentException(
            String.format("CNAME loop detected for \"%s\"", current));
      }

      if (CloudSqlInstanceName.isValidInstanceName(current)) {
        return new CloudSqlInstanceName(current, name);
      }

      Matcher pscDnsMatcher =
          CloudSqlInstanceName.INSTANCE_DNS_NAME_PATTERN.matcher(
              cleanCurrent.toLowerCase(Locale.ROOT));
      if (pscDnsMatcher.matches() && !pscDnsMatcher.group(3).equals("global")) {
        String region = pscDnsMatcher.group(3);
        String dnsNameWithDot = cleanCurrent.endsWith(".") ? cleanCurrent : cleanCurrent + ".";
        try {
          String connectionName =
              connectionInfoRepository.resolveConnectionName(region, dnsNameWithDot);
          return new CloudSqlInstanceName(connectionName, name);
        } catch (Exception ex) {
          throw new IllegalArgumentException("Failed to resolve PSC DNS name: " + cleanCurrent, ex);
        }
      }

      if (!CloudSqlInstanceName.isValidDomain(current)) {
        throw new IllegalArgumentException(
            String.format("[%s] CNAME target is not a valid domain name", current));
      }

      // Check CNAME before TXT so a forged TXT record at a CNAME owner name cannot preempt
      // CNAME -> ResolveConnectSettings resolution.
      String cname = null;
      try {
        cname = this.dnsResolver.resolveCname(current);
      } catch (NameNotFoundException ignored) {
        // No CNAME record found; fall back to TXT lookup.
      }

      if (cname != null && !cname.isEmpty()) {
        // Preserve any trailing dot returned by DNS CNAME records so subsequent CNAME-hop lookups
        // remain absolute FQDNs.
        current = cname.toLowerCase(Locale.ROOT);
        continue;
      }

      final String finalCurrent = current;
      Collection<String> instanceNames;
      try {
        instanceNames = this.dnsResolver.resolveTxt(finalCurrent);
      } catch (NameNotFoundException ne) {
        throw new IllegalArgumentException(
            String.format(
                "Unable to resolve TXT record containing the instance name for "
                    + "domain name \"%s\".",
                current),
            ne);
      }

      if (instanceNames == null || instanceNames.isEmpty()) {
        throw new IllegalArgumentException(
            String.format(
                "Unable to resolve TXT record containing the instance name for "
                    + "domain name \"%s\".",
                current));
      }

      // Collect distinct valid Cloud SQL instance connection names from TXT records and fail
      // closed if more than one distinct instance is advertised. Non-ICN TXT records (such as SPF
      // or domain verification records) are ignored.
      Map<String, CloudSqlInstanceName> validNames = new LinkedHashMap<>();
      for (String target : instanceNames) {
        try {
          // Always preserve the originally configured domain name so TLS verification
          // validates the user-configured domain rather than an untrusted CNAME target.
          CloudSqlInstanceName parsed = new CloudSqlInstanceName(target, name);
          validNames.putIfAbsent(parsed.getConnectionName(), parsed);
        } catch (IllegalArgumentException e) {
          logger.info(
              "Unable to parse instance name in TXT record for "
                  + "domain name \"{}\" with target \"{}\"",
              finalCurrent,
              target,
              e);
        }
      }

      if (validNames.size() == 1) {
        return validNames.values().iterator().next();
      }
      if (validNames.size() > 1) {
        throw new IllegalArgumentException(
            String.format(
                "Multiple valid Cloud SQL instance connection names found in TXT records for"
                    + " \"%s\".",
                finalCurrent));
      }
      throw new IllegalArgumentException(
          String.format("Unable to parse values of TXT record for \"%s\".", finalCurrent));
    }

    throw new IllegalArgumentException(
        String.format("CNAME lookup limit exceeded (max 10) for \"%s\"", name));
  }
}
