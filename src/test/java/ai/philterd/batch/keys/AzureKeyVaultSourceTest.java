/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.keys;

import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.RunConfig;
import ai.philterd.batch.run.Formats.KeyPin;
import ai.philterd.batch.run.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Against a local server answering as Key Vault's REST API does. Every value is invented. */
class AzureKeyVaultSourceTest {

    private static final String SECRET = FakeKeyVault.SECRET;
    private static final String V1 = "an invented value of more than thirty-two bytes, version one";
    private static final String V2 = "an invented value of more than thirty-two bytes, version two";
    private static final String ID1 = "0123456789abcdef0123456789abcdef";
    private static final String ID2 = "fedcba9876543210fedcba9876543210";

    private FakeKeyVault vault;

    @BeforeEach
    void start() {
        vault = new FakeKeyVault();
    }

    @AfterEach
    void stop() {
        vault.close();
    }

    private RunConfig.Pseudonymization settings() {
        return new RunConfig.Pseudonymization(null, vault.endpoint(), null, null, null, SECRET);
    }

    private SecretSource source() {
        return FakeKeyVault.source(settings());
    }

    @Test
    void readsTheCurrentVersionAndAPinnedOne() {
        vault.versions.put(ID1, V1);
        vault.versions.put(ID2, V2);
        final MasterSecret current = source().get(SECRET, null);
        assertEquals(ID2, current.versionId());
        assertArrayEquals(V2.getBytes(StandardCharsets.UTF_8), current.value());
        final MasterSecret pinned = source().get(SECRET, ID1);
        assertEquals(ID1, pinned.versionId());
        assertArrayEquals(V1.getBytes(StandardCharsets.UTF_8), pinned.value());
        assertEquals(List.of("/secrets/philter-batch-pseudonymization", "/secrets/philter-batch-pseudonymization/"
                + ID1), vault.paths);
        assertEquals(List.of("api-version=" + AzureKeyVaultSource.API_VERSION,
                "api-version=" + AzureKeyVaultSource.API_VERSION), vault.queries);
    }

    @Test
    void sendsABearerTokenForTheCloudsKeyVaultAudience() {
        vault.versions.put(ID1, V1);
        final List<String> scopes = new ArrayList<>();
        new AzureKeyVaultSource(settings(), scope -> {
            scopes.add(scope);
            return "invented-token";
        }).get(SECRET, null);
        assertEquals("Bearer invented-token", vault.authorizations.getLast());
        new AzureKeyVaultSource(settings(), scope -> {
            scopes.add(scope);
            return null;
        }).get("https://example-vault.vault.azure.cn/secrets/philter-batch-pseudonymization", null);
        assertEquals("null", vault.authorizations.getLast());
        assertEquals(List.of("https://vault.azure.net/.default", "https://vault.azure.cn/.default"), scopes);
    }

    @Test
    void theSameValueGivesTheSameKeysAsTheOtherSources() {
        vault.versions.put(ID1, V1);
        final RunKeys fromAzure = RunKeys.derive(settings(), source().get(SECRET, null));
        final RunKeys fromAws = RunKeys.derive(FakeSecrets.ARN, new MasterSecret(V1.getBytes(StandardCharsets.UTF_8),
                "a-version-id"));
        assertEquals(fromAws.fpe().getKey(), fromAzure.fpe().getKey());
        assertEquals(fromAws.crypto().getKey(), fromAzure.crypto().getKey());
        assertEquals(fromAws.hmac().getKey(), fromAzure.hmac().getKey());
        assertEquals(fromAws.shiftKey(), fromAzure.shiftKey());
        assertEquals(new KeyPin(null, null, ID1, fromAws.pin().fingerprint(), null, SECRET), fromAzure.pin());
        final String json = new String(Json.write(fromAzure.pin()), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"azure_secret\":\"" + SECRET + "\"") && !json.contains("secret_arn")
                && !json.contains("gcp_secret"), json);
        assertEquals(fromAzure.pin(), Json.read(json.getBytes(StandardCharsets.UTF_8), KeyPin.class));
    }

    @Test
    void errorsGiveTheStatusAndCodeWithoutAValue() {
        vault.versions.put(ID1, V1);
        final String missing = assertThrows(ConfigException.class, () -> source().get(SECRET, ID2)).getMessage();
        assertEquals("Could not read the pseudonymization secret " + SECRET + " (version " + ID2
                + "): 404 SecretNotFound.", missing);
        vault.disabled.add(ID1);
        final String disabled = assertThrows(ConfigException.class, () -> source().get(SECRET, ID1)).getMessage();
        assertTrue(disabled.endsWith(": 403 Forbidden/SecretDisabled."), disabled);
        assertFalse(disabled.contains(V1), disabled);
        vault.close();
        final ConfigException unreachable = assertThrows(ConfigException.class, () -> source().get(SECRET, ID1));
        assertTrue(unreachable.getMessage().startsWith("Could not reach Key Vault"), unreachable.getMessage());
        assertInstanceOf(java.io.IOException.class, unreachable.getCause());
    }

    @Test
    void aPinnedVersionMustBeAVersionIdentifier() {
        // A pinned version is read from run.json in the bucket.
        for (final String version : new String[]{"latest", "1", ID1 + "/../other", ID1.toUpperCase(), "", ID1 + "0"}) {
            final String message = assertThrows(ConfigException.class, () -> source().get(SECRET, version),
                    version).getMessage();
            assertTrue(message.contains("is not a Key Vault version identifier"), message);
        }
        assertEquals(List.of(), vault.paths, "nothing was requested");
    }

    @Test
    void aResponseWithoutAVersionValueOrTheSecretsNameIsRefused() {
        final String other = "{\"value\":\"x\",\"id\":\"https://example-vault.vault.azure.net/secrets/other/" + ID1
                + "\"}";
        final String noVersion = "{\"value\":\"x\",\"id\":\"" + SECRET + "\"}";
        final String noValue = "{\"id\":\"" + SECRET + "/" + ID1 + "\"}";
        for (final String body : new String[]{other, noVersion, noValue, "not json"}) {
            assertThrows(ConfigException.class, () -> AzureKeyVaultSource.secret("x", "philter-batch-pseudonymization",
                    body.getBytes(StandardCharsets.UTF_8)), body);
        }
        // Key Vault's names are case-insensitive.
        assertEquals(ID1, AzureKeyVaultSource.secret("x", "Philter-Batch-Pseudonymization",
                ("{\"value\":\"x\",\"id\":\"" + SECRET + "/" + ID1 + "\"}").getBytes(StandardCharsets.UTF_8))
                .versionId());
    }

}
