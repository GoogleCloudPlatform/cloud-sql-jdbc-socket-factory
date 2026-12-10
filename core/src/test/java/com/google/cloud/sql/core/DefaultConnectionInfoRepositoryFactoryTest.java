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

import com.google.api.client.http.GenericUrl;
import com.google.api.client.http.HttpRequest;
import com.google.api.client.http.HttpRequestInitializer;
import com.google.api.client.http.HttpResponseException;
import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.http.LowLevelHttpResponse;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpRequest;
import com.google.api.client.testing.http.MockLowLevelHttpResponse;
import com.google.api.services.sqladmin.SQLAdmin;
import com.google.api.services.sqladmin.model.GenerateEphemeralCertRequest;
import com.google.cloud.sql.ConnectorConfig;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class DefaultConnectionInfoRepositoryFactoryTest {

  private static final String AUTH_HEADER = "Bearer test-token";

  /** Records requests and answers every request with a cross-origin 302 redirect. */
  private static class RedirectingTransport extends MockHttpTransport {
    final List<String> urls = Collections.synchronizedList(new ArrayList<>());
    final List<String> authHeaders = Collections.synchronizedList(new ArrayList<>());

    @Override
    public LowLevelHttpRequest buildRequest(String method, String url) {
      urls.add(url);
      return new MockLowLevelHttpRequest(url) {
        @Override
        public LowLevelHttpResponse execute() {
          authHeaders.add(getFirstHeaderValue("Authorization"));
          return new MockLowLevelHttpResponse()
              .setStatusCode(302)
              .addHeader("Location", "https://redirect.example.com/elsewhere");
        }
      };
    }
  }

  @Test
  public void sqlAdminRequestsDoNotFollowRedirects() throws Exception {
    RedirectingTransport transport = new RedirectingTransport();
    HttpRequestInitializer credentials =
        request -> request.getHeaders().setAuthorization(AUTH_HEADER);

    SQLAdmin client =
        new DefaultConnectionInfoRepositoryFactory("test-agent")
            .buildApiClient(transport, credentials, new ConnectorConfig.Builder().build());

    SQLAdmin.Connect.GenerateEphemeralCert call =
        client
            .connect()
            .generateEphemeralCert("my-project", "my-instance", new GenerateEphemeralCertRequest());
    HttpResponseException ex = assertThrows(HttpResponseException.class, call::execute);

    assertThat(ex.getStatusCode()).isEqualTo(302);
    // Only the original request was sent; the redirect was not followed.
    assertThat(transport.urls).hasSize(1);
    assertThat(transport.urls.get(0)).startsWith("https://sqladmin.googleapis.com/");
    // The credentials initializer is still applied to the original request.
    assertThat(transport.authHeaders).containsExactly(AUTH_HEADER);
  }

  @Test
  public void disableRedirectsChainsDelegate() throws Exception {
    MockHttpTransport transport = new MockHttpTransport();
    HttpRequest request =
        transport
            .createRequestFactory(
                DefaultConnectionInfoRepositoryFactory.disableRedirects(
                    r -> r.getHeaders().setAuthorization(AUTH_HEADER)))
            .buildGetRequest(new GenericUrl("https://example.com"));

    assertThat(request.getFollowRedirects()).isFalse();
    assertThat(request.getHeaders().getAuthorization()).isEqualTo(AUTH_HEADER);
  }

  @Test
  public void disableRedirectsAllowsNullDelegate() throws Exception {
    MockHttpTransport transport = new MockHttpTransport();
    HttpRequest request =
        transport
            .createRequestFactory(DefaultConnectionInfoRepositoryFactory.disableRedirects(null))
            .buildGetRequest(new GenericUrl("https://example.com"));

    assertThat(request.getFollowRedirects()).isFalse();
  }
}
