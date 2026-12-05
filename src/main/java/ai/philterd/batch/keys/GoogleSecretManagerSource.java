/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.keys;

import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.RunConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.auth.Credentials;
import com.google.auth.oauth2.GoogleCredentials;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.zip.CRC32C;

/**
 * Reads the secret from Google Secret Manager with its REST API's {@code versions.access}, with Application Default
 * Credentials (the pod's Google service account through Workload Identity on GKE). The value is the version's data,
 * exactly; its CRC32C, which Secret Manager returns, is checked. A version is its number. Messages never carry the
 * value.
 */
public final class GoogleSecretManagerSource implements SecretSource {

    static final String ENDPOINT = "https://secretmanager.googleapis.com";

    /** A version's number. A pinned version is read from run.json in the bucket, so nothing else is accepted. */
    static final Pattern VERSION = Pattern.compile("[1-9][0-9]{0,18}");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final RunConfig.Pseudonymization settings;
    private final Supplier<Credentials> credentials;

    public GoogleSecretManagerSource(final RunConfig.Pseudonymization settings) {
        this(settings, GoogleSecretManagerSource::applicationDefault);
    }

    /** @param credentials The credentials to send, or a supplier of null to send none (for a test server). */
    GoogleSecretManagerSource(final RunConfig.Pseudonymization settings, final Supplier<Credentials> credentials) {
        this.settings = settings;
        this.credentials = credentials;
    }

    private static Credentials applicationDefault() {
        try {
            return GoogleCredentials.getApplicationDefault()
                    .createScoped(List.of("https://www.googleapis.com/auth/cloud-platform"));
        } catch (final IOException e) {
            throw new ConfigException("Could not find Google credentials for the pseudonymization secret (Application "
                    + "Default Credentials, such as GKE Workload Identity): " + e.getClass().getSimpleName() + ".", e);
        }
    }

    @Override
    public MasterSecret get(final String secretId, final String versionId) {
        if (versionId != null && !VERSION.matcher(versionId).matches()) {
            throw new ConfigException("The pseudonymization secret's version '" + versionId + "' is not a Secret "
                    + "Manager version number.");
        }
        final String what = "the pseudonymization secret " + secretId
                + (versionId == null ? "" : " (version " + versionId + ")");
        final String endpoint = (settings.endpoint() == null ? ENDPOINT : settings.endpoint()).replaceAll("/+$", "");
        final URI uri = URI.create(endpoint + "/v1/" + secretId + "/versions/"
                + (versionId == null ? "latest" : versionId) + ":access");
        final HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).GET();
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
            final Credentials sent = credentials.get();
            if (sent != null) {
                for (final Map.Entry<String, List<String>> header : sent.getRequestMetadata(uri).entrySet()) {
                    for (final String value : header.getValue()) {
                        request.header(header.getKey(), value);
                    }
                }
            }
            final HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new ConfigException("Could not read " + what + ": " + response.statusCode() + " "
                        + errorStatus(response.body()) + ".");
            }
            return secret(what, response.body());
        } catch (final IOException e) {
            throw new ConfigException("Could not reach Secret Manager for " + what + ": "
                    + e.getClass().getSimpleName() + ".", e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConfigException("Reading " + what + " was interrupted.", e);
        }
    }

    /** The version's data and number from an access response, after checking the data's CRC32C. */
    static MasterSecret secret(final String what, final byte[] body) {
        final JsonNode response;
        try {
            response = JSON.readTree(body);
        } catch (final IOException e) {
            throw new ConfigException("Secret Manager's response for " + what + " is not JSON.");
        }
        final String name = response.path("name").asText("");
        final String version = name.substring(name.lastIndexOf('/') + 1);
        final JsonNode payload = response.path("payload");
        if (!name.contains("/versions/") || !VERSION.matcher(version).matches() || !payload.path("data").isTextual()) {
            throw new ConfigException("Secret Manager's response for " + what + " has no version number or data.");
        }
        final byte[] value;
        try {
            value = Base64.getDecoder().decode(payload.path("data").asText());
        } catch (final IllegalArgumentException e) {
            throw new ConfigException("Secret Manager's response for " + what + " has data that is not base64.");
        }
        if (payload.hasNonNull("dataCrc32c")) {
            final CRC32C crc = new CRC32C();
            crc.update(value);
            if (crc.getValue() != payload.path("dataCrc32c").asLong(-1)) {
                throw new ConfigException("The data Secret Manager returned for " + what + " does not match its "
                        + "checksum.");
            }
        }
        return new MasterSecret(value, version);
    }

    /** The error's status, such as NOT_FOUND or PERMISSION_DENIED, from an error response, without its message. */
    static String errorStatus(final byte[] body) {
        try {
            return JSON.readTree(body).path("error").path("status").asText("");
        } catch (final IOException e) {
            return "";
        }
    }

}
