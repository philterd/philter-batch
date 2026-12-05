/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.keys;

import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.RunConfig;
import ai.philterd.batch.run.Formats.KeyPin;
import ai.philterd.batch.run.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every value is invented. */
class KubernetesSecretSourceTest {

    private static final String NAME = "philter-batch-pseudonymization";
    private static final String V1 = "an invented value of more than thirty-two bytes, version one";
    private static final String V2 = "an invented value of more than thirty-two bytes, version two";

    @TempDir
    Path dir;

    private KubernetesSecretSource source() {
        return new KubernetesSecretSource(new RunConfig.Pseudonymization(null, null, NAME, dir.toString()));
    }

    private String refused(final String versionId) {
        return assertThrows(ConfigException.class, () -> source().get(NAME, versionId)).getMessage();
    }

    @Test
    void readsTheCurrentVersionAndAPinnedOne() throws Exception {
        Files.writeString(dir.resolve("v1"), V1);
        Files.writeString(dir.resolve("v2"), V2);
        // As kubectl writes a key from a file: a trailing newline on current is not part of the version's name.
        Files.writeString(dir.resolve("current"), "v2\n");
        final MasterSecret current = source().get(NAME, null);
        assertEquals("v2", current.versionId());
        assertArrayEquals(V2.getBytes(StandardCharsets.UTF_8), current.value());
        assertEquals("v1", source().get(NAME, "v1").versionId());
        assertArrayEquals(V1.getBytes(StandardCharsets.UTF_8), source().get(NAME, "v1").value());
    }

    @Test
    void aVersionsValueIsItsBytesExactly() throws Exception {
        // A trailing newline is part of the value, as it would be in a Secrets Manager secret's string.
        Files.writeString(dir.resolve("v1"), V1 + "\n");
        assertArrayEquals((V1 + "\n").getBytes(StandardCharsets.UTF_8), source().get(NAME, "v1").value());
    }

    @Test
    void theSameValueGivesTheSameKeysAsInSecretsManager() throws Exception {
        Files.writeString(dir.resolve("v1"), V1);
        final RunConfig.Pseudonymization kubernetes = new RunConfig.Pseudonymization(null, null, NAME, dir.toString());
        final RunKeys fromKubernetes = RunKeys.derive(kubernetes, source().get(NAME, "v1"));
        final RunKeys fromAws = RunKeys.derive(FakeSecrets.ARN, new MasterSecret(V1.getBytes(StandardCharsets.UTF_8),
                "a-version-id"));
        assertEquals(fromAws.fpe().getKey(), fromKubernetes.fpe().getKey());
        assertEquals(fromAws.hmac().getKey(), fromKubernetes.hmac().getKey());
        assertEquals(fromAws.shiftKey(), fromKubernetes.shiftKey());
        assertEquals(fromAws.pin().fingerprint(), fromKubernetes.pin().fingerprint());
        assertEquals(new KeyPin(null, NAME, "v1", fromAws.pin().fingerprint()), fromKubernetes.pin());
    }

    @Test
    void aMissingKeyIsNamedWithoutAValue() throws Exception {
        Files.writeString(dir.resolve("v1"), V1);
        assertTrue(refused(null).contains("has no key current"), refused(null));
        assertTrue(refused("v2").contains("it has no key v2"), refused("v2"));
        assertFalse(refused("v2").contains(V1), refused("v2"));
    }

    @Test
    void aVersionThatIsNotAKeyIsRefused() throws Exception {
        // A pinned version is read from run.json in the bucket: a path, a hidden entry, or current is not a version.
        Files.writeString(dir.resolve("current"), "v1");
        for (final String version : new String[]{"../outside", "..data", ".hidden", "current", "a/b", ""}) {
            assertTrue(refused(version).contains("is not a version's key"), version + ": " + refused(version));
        }
        Files.writeString(dir.resolve("current"), "../outside");
        assertTrue(refused(null).contains("is not a version's key"), refused(null));
    }

    @Test
    void aSecretsManagerPinIsWrittenAsBefore() {
        // Runs pinned before Kubernetes Secrets existed resume, and the pin's JSON for Secrets Manager is unchanged.
        final String json = new String(Json.write(new KeyPin(FakeSecrets.ARN, "a-version-id", "00ff")),
                StandardCharsets.UTF_8);
        assertFalse(json.contains("kubernetes"), json);
        assertEquals(new KeyPin(FakeSecrets.ARN, "a-version-id", "00ff"), Json.read(("{\"secret_arn\":\""
                + FakeSecrets.ARN + "\",\"version_id\":\"a-version-id\",\"fingerprint\":\"00ff\"}")
                .getBytes(StandardCharsets.UTF_8), KeyPin.class));
    }

}
