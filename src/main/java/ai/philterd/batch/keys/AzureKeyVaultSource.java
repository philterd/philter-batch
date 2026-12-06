/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.keys;

import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.RunConfig;
import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenRequestContext;
import com.azure.identity.DefaultAzureCredentialBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Reads the secret from Azure Key Vault with its REST API's Get Secret, with {@code DefaultAzureCredential} (the pod's
 * managed identity through Workload Identity on AKS). The value is the secret's text as UTF-8, exactly, as a Secrets
 * Manager {@code SecretString} is. A version is Key Vault's 32-character version identifier. Messages never carry the
 * value.
 */
public final class AzureKeyVaultSource implements SecretSource {

    static final String API_VERSION = "2025-07-01";

    /** A version's identifier. A pinned version is read from run.json in the bucket, so nothing else is accepted. */
    static final Pattern VERSION = Pattern.compile("[0-9a-f]{32}");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final RunConfig.Pseudonymization settings;
    private final Function<String, String> tokens;

    public AzureKeyVaultSource(final RunConfig.Pseudonymization settings) {
        this(settings, AzureKeyVaultSource::defaultCredential);
    }

    /** @param tokens From a token scope, the bearer token to send, or null to send none (for a test server). */
    AzureKeyVaultSource(final RunConfig.Pseudonymization settings, final Function<String, String> tokens) {
        this.settings = settings;
        this.tokens = tokens;
    }

    private static String defaultCredential(final String scope) {
        try {
            final AccessToken token = new DefaultAzureCredentialBuilder().build()
                    .getTokenSync(new TokenRequestContext().addScopes(scope));
            return token.getToken();
        } catch (final RuntimeException e) {
            throw new ConfigException("Could not get an Azure token for the pseudonymization secret "
                    + "(DefaultAzureCredential, such as AKS Workload Identity): " + e.getClass().getSimpleName() + ".",
                    e);
        }
    }

    @Override
    public MasterSecret get(final String secretId, final String versionId) {
        if (versionId != null && !VERSION.matcher(versionId).matches()) {
            throw new ConfigException("The pseudonymization secret's version '" + versionId + "' is not a Key Vault "
                    + "version identifier.");
        }
        final String what = "the pseudonymization secret " + secretId
                + (versionId == null ? "" : " (version " + versionId + ")");
        final URI identifier = URI.create(secretId);
        final String name = identifier.getPath().substring("/secrets/".length());
        // The token's audience is the cloud's Key Vault domain: the vault's host without the vault's name.
        final String host = identifier.getHost();
        final String scope = "https://" + host.substring(host.indexOf('.') + 1) + "/.default";
        final String base = settings.endpoint() == null ? identifier.getScheme() + "://" + host
                : settings.endpoint().replaceAll("/+$", "");
        final URI uri = URI.create(base + "/secrets/" + name + (versionId == null ? "" : "/" + versionId)
                + "?api-version=" + API_VERSION);
        final HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).GET();
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
            final String token = tokens.apply(scope);
            if (token != null) {
                request.header("Authorization", "Bearer " + token);
            }
            final HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new ConfigException("Could not read " + what + ": " + response.statusCode() + " "
                        + errorCode(response.body()) + ".");
            }
            final MasterSecret secret = secret(what, name, response.body());
            if (versionId != null && !versionId.equals(secret.versionId())) {
                throw new ConfigException("Key Vault returned version " + secret.versionId() + " for " + what + ".");
            }
            return secret;
        } catch (final IOException e) {
            throw new ConfigException("Could not reach Key Vault for " + what + ": " + e.getClass().getSimpleName()
                    + ".", e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConfigException("Reading " + what + " was interrupted.", e);
        }
    }

    /** The value and version from a Get Secret response, whose {@code id} must name the secret asked for. */
    static MasterSecret secret(final String what, final String name, final byte[] body) {
        final JsonNode response;
        try {
            response = JSON.readTree(body);
        } catch (final IOException e) {
            throw new ConfigException("Key Vault's response for " + what + " is not JSON.");
        }
        final String[] id = response.path("id").asText("").split("/");
        if (id.length < 3 || !id[id.length - 3].equals("secrets") || !id[id.length - 2].equalsIgnoreCase(name)
                || !VERSION.matcher(id[id.length - 1]).matches() || !response.path("value").isTextual()) {
            throw new ConfigException("Key Vault's response for " + what + " has no version or value.");
        }
        return new MasterSecret(response.path("value").asText().getBytes(StandardCharsets.UTF_8), id[id.length - 1]);
    }

    /**
     * The error's code, such as SecretNotFound or Forbidden, and its inner code when there is one (SecretDisabled,
     * ForbiddenByRbac), from an error response, without its message.
     */
    static String errorCode(final byte[] body) {
        try {
            final JsonNode error = JSON.readTree(body).path("error");
            final String inner = error.path("innererror").path("code").asText("");
            return error.path("code").asText("") + (inner.isEmpty() ? "" : "/" + inner);
        } catch (final IOException e) {
            return "";
        }
    }

}
