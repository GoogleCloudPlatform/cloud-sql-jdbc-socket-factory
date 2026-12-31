/*
 * Copyright 2020 Google Inc.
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

import static io.r2dbc.spi.ConnectionFactoryOptions.HOST;
import static io.r2dbc.spi.ConnectionFactoryOptions.PORT;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import io.r2dbc.spi.ConnectionFactoryOptions;
import io.r2dbc.spi.ConnectionFactoryProvider;
import java.io.IOException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Supplier;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** {@link ConnectionFactory} for accessing Cloud SQL instances via R2DBC protocol. */
public class CloudSqlConnectionFactory implements ConnectionFactory {

  private static final Logger logger = LoggerFactory.getLogger(CloudSqlConnectionFactory.class);

  public static final int SERVER_PROXY_PORT = 3307;
  private final Supplier<ConnectionFactoryProvider> supplier;
  private final ConnectionFactoryOptions.Builder builder;
  private final ConnectionConfig config;
  private final Supplier<InternalConnectorRegistry> registry;

  /** Creates an instance of ConnectionFactory that pulls and sets host ip before delegating. */
  public CloudSqlConnectionFactory(
      ConnectionConfig config,
      Supplier<ConnectionFactoryProvider> supplier,
      ConnectionFactoryOptions.Builder builder) {
    this(config, supplier, builder, InternalConnectorRegistry::getInstance);
  }

  CloudSqlConnectionFactory(
      ConnectionConfig config,
      Supplier<ConnectionFactoryProvider> supplier,
      ConnectionFactoryOptions.Builder builder,
      Supplier<InternalConnectorRegistry> registry) {
    this.config = config;
    this.supplier = supplier;
    this.builder = builder;
    this.registry = registry;
  }

  @Override
  public Publisher<? extends Connection> create() {
    InternalConnectorRegistry connectorRegistry = registry.get();
    String hostIp =
        connectorRegistry.getConnectionMetadata(config).getPreferredIpAddresses().get(0);
    builder.option(HOST, hostIp).option(PORT, SERVER_PROXY_PORT);
    return Mono.from(supplier.get().create(builder.build()).create())
        // A socket or TLS failure may mean the cached connection info is stale, e.g. the server
        // CA was rotated and the handshake now fails. Force a refresh so the next attempt uses
        // fresh data, the same way Connector does for JDBC when the socket connect fails. Other
        // errors, such as a wrong password or a database error, leave the cache alone, so a
        // retry loop with bad credentials does not call the Admin API on every attempt.
        .doOnError(
            CloudSqlConnectionFactory::isConnectionFailure, e -> forceRefresh(connectorRegistry))
        .map(c -> new CloudSqlConnection(config, c));
  }

  private void forceRefresh(InternalConnectorRegistry connectorRegistry) {
    Mono.fromRunnable(() -> connectorRegistry.forceRefresh(config))
        // Execute in a default scheduler to prevent blocking.
        .subscribeOn(Schedulers.boundedElastic())
        .subscribe(
            null,
            err ->
                logger.debug(
                    String.format(
                        "[%s] Failed to force a refresh after a failed connection attempt.",
                        config.getCloudSqlInstance()),
                    err));
  }

  /**
   * Returns true if the connection attempt failed in the transport, i.e. an {@link IOException}
   * such as a refused connection or a failed TLS handshake is somewhere in the cause chain. Drivers
   * wrap these, e.g. in an {@code R2dbcNonTransientResourceException}, so the whole chain is
   * checked. {@link Error}s are never treated as connection failures.
   */
  static boolean isConnectionFailure(Throwable t) {
    if (t instanceof Error) {
      return false;
    }
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Throwable cause = t; cause != null && seen.add(cause); cause = cause.getCause()) {
      if (cause instanceof IOException) {
        return true;
      }
    }
    return false;
  }

  @Override
  public ConnectionFactoryMetadata getMetadata() {
    String hostIp =
        InternalConnectorRegistry.getInstance()
            .getConnectionMetadata(config)
            .getPreferredIpAddresses()
            .get(0);
    builder.option(HOST, hostIp).option(PORT, SERVER_PROXY_PORT);
    return supplier.get().create(builder.build()).getMetadata();
  }
}
