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

import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.util.Data;
import com.google.auth.oauth2.GoogleAuthUtils;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ImpersonatedCredentials;
import com.google.auth.oauth2.UserCredentials;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

/**
 * Validates {@code universe_domain} on {@code impersonated_service_account} and {@code
 * authorized_user} JSON credential files so unpatched {@code google-auth-library-oauth2-http}
 * releases cannot silently downgrade sovereign credentials to {@code googleapis.com}.
 */
final class ImpersonatedCredentialValidator {
  private static final String CREDENTIAL_ENV_VAR = "GOOGLE_APPLICATION_CREDENTIALS";
  private static final String IMPERSONATED_TYPE = "impersonated_service_account";
  private static final String USER_TYPE = "authorized_user";
  private static final String UNIVERSE_DOMAIN_FIELD = "universe_domain";
  private static final String SOURCE_CREDENTIALS_FIELD = "source_credentials";

  private ImpersonatedCredentialValidator() {}

  static void validateDefaultCredentialsIfPresent(GoogleCredentials credentials)
      throws IOException {
    if (!requiresFileValidation(credentials)) {
      return;
    }
    String envPath = System.getenv(CREDENTIAL_ENV_VAR);
    String wellKnownPath =
        (envPath != null && !envPath.isEmpty())
            ? null
            : GoogleAuthUtils.getWellKnownCredentialsPath();
    validateDefaultCredentialsIfPresent(credentials, envPath, wellKnownPath);
  }

  static void validateDefaultCredentialsIfPresent(
      GoogleCredentials credentials, String envPath, String wellKnownPath) throws IOException {
    if (!requiresFileValidation(credentials)) {
      return;
    }
    String targetPath = (envPath != null && !envPath.isEmpty()) ? envPath : wellKnownPath;
    if (targetPath == null || targetPath.isEmpty()) {
      return;
    }
    Path adcPath = Paths.get(targetPath);
    if (Files.isRegularFile(adcPath)) {
      validateFile(adcPath, credentials);
    }
  }

  @SuppressWarnings("unchecked")
  static void validateFile(Path credentialFile, GoogleCredentials credentials) throws IOException {
    if (credentialFile == null
        || !requiresFileValidation(credentials)
        || !Files.isRegularFile(credentialFile)) {
      return;
    }
    Map<String, Object> json;
    try (InputStream in = Files.newInputStream(credentialFile)) {
      json = GsonFactory.getDefaultInstance().createJsonParser(in).parseAndClose(Map.class);
    }
    if (json == null) {
      return;
    }
    Object rawType = json.get("type");
    if (IMPERSONATED_TYPE.equals(rawType) && credentials instanceof ImpersonatedCredentials) {
      String configuredUniverse = extractUniverseDomain(json);
      String sourceConfiguredUniverse = extractNestedSourceUniverseDomain(json);
      String credentialUniverse = credentials.getUniverseDomain();
      if (configuredUniverse != null && !configuredUniverse.equals(credentialUniverse)) {
        throw new IOException(
            String.format(
                "Universe domain %s in source credentials does not match %s universe domain"
                    + " set for impersonated credentials.",
                credentialUniverse, configuredUniverse));
      }
      if (sourceConfiguredUniverse != null
          && !sourceConfiguredUniverse.equals(credentialUniverse)) {
        throw new IOException(
            String.format(
                "Universe domain %s in source credentials does not match %s universe domain"
                    + " configured in source_credentials.",
                credentialUniverse, sourceConfiguredUniverse));
      }
    } else if (USER_TYPE.equals(rawType) && credentials instanceof UserCredentials) {
      String configuredUniverse = extractUniverseDomain(json);
      String credentialUniverse = credentials.getUniverseDomain();
      if (configuredUniverse != null && !configuredUniverse.equals(credentialUniverse)) {
        throw new IOException(
            String.format(
                "Universe domain %s in credentials does not match %s universe domain"
                    + " set in credential file.",
                credentialUniverse, configuredUniverse));
      }
    }
  }

  private static boolean requiresFileValidation(GoogleCredentials credentials) {
    return credentials instanceof ImpersonatedCredentials || credentials instanceof UserCredentials;
  }

  private static String extractNestedSourceUniverseDomain(Map<?, ?> json) throws IOException {
    Object rawSource = json.get(SOURCE_CREDENTIALS_FIELD);
    if (rawSource == null || Data.isNull(rawSource) || !(rawSource instanceof Map)) {
      return null;
    }
    return extractUniverseDomain((Map<?, ?>) rawSource);
  }

  private static String extractUniverseDomain(Map<?, ?> json) throws IOException {
    Object rawUniverse = json.get(UNIVERSE_DOMAIN_FIELD);
    if (rawUniverse == null || Data.isNull(rawUniverse)) {
      return null;
    }
    if (!(rawUniverse instanceof String)) {
      throw new IOException(
          "Invalid " + UNIVERSE_DOMAIN_FIELD + " value in credential file: expected string.");
    }
    String configuredUniverse = ((String) rawUniverse).trim();
    return configuredUniverse.isEmpty() ? null : configuredUniverse;
  }
}
