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
import java.util.Objects;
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
    IllegalArgumentException txtException = null;
    Set<String> visited = new HashSet<>();

    for (int depth = 0; depth < 10; depth++) {
      if (!visited.add(current.toLowerCase())) {
        throw new IllegalArgumentException(
            String.format("CNAME loop detected for \"%s\"", current));
      }

      if (CloudSqlInstanceName.isValidInstanceName(current)) {
        return new CloudSqlInstanceName(current, name);
      }

      String cleanCurrent =
          current.endsWith(".") ? current.substring(0, current.length() - 1) : current;
      Matcher pscDnsMatcher =
          CloudSqlInstanceName.INSTANCE_DNS_NAME_PATTERN.matcher(cleanCurrent.toLowerCase());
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

      final String finalCurrent = current; // Effectively final copy for lambda
      Collection<String> instanceNames;
      try {
        instanceNames = this.dnsResolver.resolveTxt(finalCurrent);
        if (!instanceNames.isEmpty()) {
          // Use the first valid instance name from the list
          return instanceNames.stream()
              .map(
                  target -> {
                    try {
                      // Always preserve the originally configured domain name so TLS verification
                      // validates the user-configured domain rather than an untrusted CNAME target.
                      return new CloudSqlInstanceName(target, name);
                    } catch (IllegalArgumentException e) {
                      logger.info(
                          "Unable to parse instance name in TXT record for "
                              + "domain name \"{}\" with target \"{}\"",
                          finalCurrent,
                          target,
                          e);
                      return null;
                    }
                  })
              .filter(Objects::nonNull)
              .findFirst()
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          String.format(
                              "Unable to parse values of TXT record for \"%s\".", finalCurrent)));
        }
      } catch (NameNotFoundException ne) {
        txtException =
            new IllegalArgumentException(
                String.format(
                    "Unable to resolve TXT record containing the instance name for "
                        + "domain name \"%s\".",
                    current),
                ne);
      }

      // If TXT lookup failed or returned no valid records, check CNAME record
      String cname;
      try {
        cname = this.dnsResolver.resolveCname(current);
      } catch (NameNotFoundException ne) {
        // If CNAME lookup also fails, throw the original TXT exception
        if (txtException != null) {
          throw txtException;
        }
        throw new IllegalArgumentException(
            String.format("Unable to resolve CNAME record for domain name \"%s\".", current), ne);
      }

      cname = cname.endsWith(".") ? cname.substring(0, cname.length() - 1) : cname;
      current = cname;
    }

    throw new IllegalArgumentException(
        String.format("CNAME lookup limit exceeded (max 10) for \"%s\"", name));
  }
}
