/*
 * Copyright 2026 Google LLC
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

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.Wrapped;
import java.lang.reflect.Proxy;
import org.junit.Test;

public class CloudSqlConnectionTest {
  private final Connection delegate =
      (Connection)
          Proxy.newProxyInstance(
              Connection.class.getClassLoader(),
              new Class<?>[] {Connection.class},
              (proxy, method, args) -> {
                throw new AssertionError("Unexpected call to " + method);
              });

  private final Wrapped<Connection> connection =
      new CloudSqlConnection(new ConnectionConfig.Builder().build(), delegate);

  @Test
  public void unwrapReturnsDriverConnection() {
    assertThat(connection.unwrap()).isSameInstanceAs(delegate);
  }

  @Test
  public void unwrapReturnsNullForUnsupportedType() {
    assertThat(connection.unwrap(String.class)).isNull();
  }
}
