/*
 * Copyright 2023 Google LLC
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
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.auth.oauth2.GoogleCredentials;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class FileCredentialFactoryTest {

  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void getCredentials_failsWhenNoFileExists() {
    FileCredentialFactory f = new FileCredentialFactory("nope");
    assertThrows(IllegalStateException.class, f::getCredentials);
  }

  @Test
  public void getCredentials_loadsFromFilePath() {
    String path = FileCredentialFactoryTest.class.getResource("/sample-credentials.json").getFile();
    FileCredentialFactory f = new FileCredentialFactory(path);
    GoogleCredentials c = f.getCredentials();
    assertThat(c.getQuotaProjectId()).isEqualTo("sample");
  }

  @Test
  public void getCredentials_rejectsImpersonatedCredentialsWithSovereignUniverseDomain()
      throws IOException {
    Path file =
        writeCredentialFile(
            "impersonated_sovereign.json",
            "{\n"
                + "  \"type\": \"impersonated_service_account\",\n"
                + "  \"universe_domain\": \"test-universe.test\",\n"
                + "  \"service_account_impersonation_url\": \"https://iamcredentials.test-universe.test/v1/projects/-/serviceAccounts/sa@proj.iam.gserviceaccount.com:generateAccessToken\",\n"
                + "  \"source_credentials\": {\n"
                + "    \"type\": \"authorized_user\",\n"
                + "    \"client_id\": \"cid\",\n"
                + "    \"client_secret\": \"csec\",\n"
                + "    \"refresh_token\": \"rtok\"\n"
                + "  }\n"
                + "}\n");

    FileCredentialFactory factory = new FileCredentialFactory(file.toString());
    IllegalStateException ex = assertThrows(IllegalStateException.class, factory::getCredentials);
    assertThat(ex.getCause()).hasMessageThat().contains("does not match test-universe.test");
  }

  @Test
  public void getCredentials_rejectsImpersonatedCredentialsWithNestedSourceUniverseDomain()
      throws IOException {
    Path file =
        writeCredentialFile(
            "impersonated_nested_source.json",
            "{\n"
                + "  \"type\": \"impersonated_service_account\",\n"
                + "  \"service_account_impersonation_url\": \"https://iamcredentials.test-universe.test/v1/projects/-/serviceAccounts/sa@proj.iam.gserviceaccount.com:generateAccessToken\",\n"
                + "  \"source_credentials\": {\n"
                + "    \"type\": \"authorized_user\",\n"
                + "    \"universe_domain\": \"test-universe.test\",\n"
                + "    \"client_id\": \"cid\",\n"
                + "    \"client_secret\": \"csec\",\n"
                + "    \"refresh_token\": \"rtok\"\n"
                + "  }\n"
                + "}\n");

    FileCredentialFactory factory = new FileCredentialFactory(file.toString());
    IllegalStateException ex = assertThrows(IllegalStateException.class, factory::getCredentials);
    assertThat(ex.getCause()).hasMessageThat().contains("does not match test-universe.test");
  }

  @Test
  public void getCredentials_rejectsUserCredentialsWithSovereignUniverseDomain()
      throws IOException {
    Path file =
        writeCredentialFile(
            "user_sovereign.json",
            "{\n"
                + "  \"type\": \"authorized_user\",\n"
                + "  \"universe_domain\": \"test-universe.test\",\n"
                + "  \"client_id\": \"cid\",\n"
                + "  \"client_secret\": \"csec\",\n"
                + "  \"refresh_token\": \"rtok\"\n"
                + "}\n");

    FileCredentialFactory factory = new FileCredentialFactory(file.toString());
    IllegalStateException ex = assertThrows(IllegalStateException.class, factory::getCredentials);
    assertThat(ex.getCause()).hasMessageThat().contains("does not match test-universe.test");
  }

  @Test
  public void getCredentials_rejectsNonStringUniverseDomain() throws IOException {
    Path file =
        writeCredentialFile(
            "impersonated_bad_universe.json",
            "{\n"
                + "  \"type\": \"impersonated_service_account\",\n"
                + "  \"universe_domain\": 123,\n"
                + "  \"service_account_impersonation_url\": \"https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/sa@proj.iam.gserviceaccount.com:generateAccessToken\",\n"
                + "  \"source_credentials\": {\n"
                + "    \"type\": \"authorized_user\",\n"
                + "    \"client_id\": \"cid\",\n"
                + "    \"client_secret\": \"csec\",\n"
                + "    \"refresh_token\": \"rtok\"\n"
                + "  }\n"
                + "}\n");

    FileCredentialFactory factory = new FileCredentialFactory(file.toString());
    IllegalStateException ex = assertThrows(IllegalStateException.class, factory::getCredentials);
    assertThat(ex.getCause()).hasMessageThat().contains("Invalid universe_domain value");
  }

  @Test
  public void getCredentials_allowsMatchingOrNullUniverseDomainOnImpersonatedJson()
      throws IOException {
    Path gduFile =
        writeCredentialFile(
            "impersonated_gdu.json",
            "{\n"
                + "  \"type\": \"impersonated_service_account\",\n"
                + "  \"universe_domain\": \"googleapis.com\",\n"
                + "  \"service_account_impersonation_url\": \"https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/sa@proj.iam.gserviceaccount.com:generateAccessToken\",\n"
                + "  \"source_credentials\": {\n"
                + "    \"type\": \"authorized_user\",\n"
                + "    \"client_id\": \"cid\",\n"
                + "    \"client_secret\": \"csec\",\n"
                + "    \"refresh_token\": \"rtok\"\n"
                + "  }\n"
                + "}\n");

    GoogleCredentials gduCreds = new FileCredentialFactory(gduFile.toString()).getCredentials();
    assertThat(gduCreds.getUniverseDomain()).isEqualTo("googleapis.com");

    Path nullUniverseFile =
        writeCredentialFile(
            "impersonated_null_universe.json",
            "{\n"
                + "  \"type\": \"impersonated_service_account\",\n"
                + "  \"universe_domain\": null,\n"
                + "  \"service_account_impersonation_url\": \"https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/sa@proj.iam.gserviceaccount.com:generateAccessToken\",\n"
                + "  \"source_credentials\": {\n"
                + "    \"type\": \"authorized_user\",\n"
                + "    \"client_id\": \"cid\",\n"
                + "    \"client_secret\": \"csec\",\n"
                + "    \"refresh_token\": \"rtok\"\n"
                + "  }\n"
                + "}\n");

    GoogleCredentials nullUniverseCreds =
        new FileCredentialFactory(nullUniverseFile.toString()).getCredentials();
    assertThat(nullUniverseCreds.getUniverseDomain()).isEqualTo("googleapis.com");
  }

  @Test
  public void validateDefaultCredentialsIfPresent_checksWellKnownAndEnvPaths() throws IOException {
    Path sovereignFile =
        writeCredentialFile(
            "adc_sovereign.json",
            "{\n"
                + "  \"type\": \"impersonated_service_account\",\n"
                + "  \"universe_domain\": \"test-universe.test\",\n"
                + "  \"service_account_impersonation_url\": \"https://iamcredentials.test-universe.test/v1/projects/-/serviceAccounts/sa@proj.iam.gserviceaccount.com:generateAccessToken\",\n"
                + "  \"source_credentials\": {\n"
                + "    \"type\": \"authorized_user\",\n"
                + "    \"client_id\": \"cid\",\n"
                + "    \"client_secret\": \"csec\",\n"
                + "    \"refresh_token\": \"rtok\"\n"
                + "  }\n"
                + "}\n");
    GoogleCredentials creds;
    try (java.io.InputStream in = Files.newInputStream(sovereignFile)) {
      creds = GoogleCredentials.fromStream(in);
    }

    IOException envEx =
        assertThrows(
            IOException.class,
            () ->
                ImpersonatedCredentialValidator.validateDefaultCredentialsIfPresent(
                    creds, sovereignFile.toString(), null));
    assertThat(envEx).hasMessageThat().contains("does not match test-universe.test");

    IOException wellKnownEx =
        assertThrows(
            IOException.class,
            () ->
                ImpersonatedCredentialValidator.validateDefaultCredentialsIfPresent(
                    creds, "", sovereignFile.toString()));
    assertThat(wellKnownEx).hasMessageThat().contains("does not match test-universe.test");
  }

  private Path writeCredentialFile(String name, String content) throws IOException {
    Path file = tempFolder.newFile(name).toPath();
    Files.write(file, content.getBytes(UTF_8));
    return file;
  }
}
