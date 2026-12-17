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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Mono;

/** {@link ConnectionFactory} for accessing Cloud SQL instances via R2DBC protocol. */
public class CloudSqlConnectionFactory implements ConnectionFactory {

  public static final int SERVER_PROXY_PORT = 3307;
  private final Supplier<ConnectionFactoryProvider> supplier;
  private final ConnectionFactoryOptions.Builder builder;
  private final ConnectionConfig config;
  private final Supplier<InternalConnectorRegistry> registrySupplier;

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
      Supplier<InternalConnectorRegistry> registrySupplier) {
    this.config = config;
    this.supplier = supplier;
    this.builder = builder;
    this.registrySupplier = registrySupplier;
  }

  @Override
  public Publisher<? extends Connection> create() {
    return Mono.defer(
            () -> {
              long startTimeNanos = System.nanoTime();
              InternalConnectorRegistry registry = registrySupplier.get();
              ConnectionMetadata metadata;
              try {
                metadata = registry.getConnectionMetadata(config);
              } catch (RuntimeException err) {
                registry.recordR2dbcConnectionFailure(config, null, startTimeNanos, err, true);
                return Mono.error(err);
              }
              Publisher<? extends Connection> delegatePublisher;
              try {
                String hostIp = metadata.getPreferredIpAddresses().get(0);
                builder.option(HOST, hostIp).option(PORT, SERVER_PROXY_PORT);
                delegatePublisher = supplier.get().create(builder.build()).create();
              } catch (RuntimeException err) {
                registry.recordR2dbcConnectionFailure(config, metadata, startTimeNanos, err, false);
                return Mono.error(err);
              }
              AtomicBoolean cancelled = new AtomicBoolean(false);
              AtomicBoolean delivered = new AtomicBoolean(false);
              AtomicReference<CloudSqlConnection> openedRef = new AtomicReference<>();
              return Mono.from(delegatePublisher)
                  .doOnError(
                      err ->
                          registry.recordR2dbcConnectionFailure(
                              config, metadata, startTimeNanos, err, false))
                  .map(
                      c -> {
                        CloudSqlConnection wrapped =
                            new CloudSqlConnection(
                                config,
                                c,
                                registry.recordR2dbcConnectionOpen(
                                    config, metadata, startTimeNanos));
                        openedRef.set(wrapped);
                        if (cancelled.get()) {
                          CloudSqlConnection toClose = openedRef.getAndSet(null);
                          if (toClose != null) {
                            closeDiscarded(toClose);
                          }
                        }
                        return wrapped;
                      })
                  .doOnNext(
                      conn -> {
                        delivered.set(true);
                        openedRef.set(null);
                      })
                  .doOnCancel(
                      () -> {
                        cancelled.set(true);
                        CloudSqlConnection toClose = openedRef.getAndSet(null);
                        if (toClose != null && !delivered.get()) {
                          closeDiscarded(toClose);
                        }
                      });
            })
        .doOnDiscard(CloudSqlConnection.class, CloudSqlConnectionFactory::closeDiscarded);
  }

  private static void closeDiscarded(CloudSqlConnection conn) {
    try {
      Mono.from(conn.close()).subscribe(v -> {}, err -> {});
    } catch (Throwable ignored) {
      // Best-effort cleanup on reactive discard/cancel.
    }
  }

  @Override
  public ConnectionFactoryMetadata getMetadata() {
    String hostIp =
        registrySupplier.get().getConnectionMetadata(config).getPreferredIpAddresses().get(0);
    builder.option(HOST, hostIp).option(PORT, SERVER_PROXY_PORT);
    return supplier.get().create(builder.build()).getMetadata();
  }
}
