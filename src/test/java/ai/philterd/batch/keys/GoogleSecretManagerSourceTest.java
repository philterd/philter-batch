/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.keys;

import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.RunConfig;
import ai.philterd.batch.run.Formats.KeyPin;
import ai.philterd.batch.run.Json;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Against a local server answering as Secret Manager's REST API does. Every value is invented. */
class GoogleSecretManagerSourceTest {

    private static final String NAME = FakeSecretManager.NAME;
    private static final String V1 = "an invented value of more than thirty-two bytes, version one";
    private static final String V2 = "an invented value of more than thirty-two bytes, version two";

    private FakeSecretManager server;
    private String endpoint;
    private Map<String, String> versions;
    private List<String> paths;
    private List<String> authorizations;

    @BeforeEach
    void start() {
        server = new FakeSecretManager();
        endpoint = server.endpoint();
        versions = server.versions;
        paths = server.paths;
        authorizations = server.authorizations;
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private RunConfig.Pseudonymization settings() {
        return new RunConfig.Pseudonymization(null, endpoint, null, null, NAME);
    }

    private GoogleSecretManagerSource source() {
        return new GoogleSecretManagerSource(settings(), () -> null);
    }

    @Test
    void readsTheLatestVersionAndAPinnedOne() {
        versions.put("1", V1);
        versions.put("2", V2);
        final MasterSecret latest = source().get(NAME, null);
        assertEquals("2", latest.versionId());
        assertArrayEquals(V2.getBytes(StandardCharsets.UTF_8), latest.value());
        final MasterSecret pinned = source().get(NAME, "1");
        assertEquals("1", pinned.versionId());
        assertArrayEquals(V1.getBytes(StandardCharsets.UTF_8), pinned.value());
        assertEquals(List.of("/v1/" + NAME + "/versions/latest:access", "/v1/" + NAME + "/versions/1:access"), paths);
    }

    @Test
    void sendsTheCredentialsHeaders() {
        versions.put("1", V1);
        final GoogleCredentials token = GoogleCredentials.create(new AccessToken("invented-token",
                new Date(System.currentTimeMillis() + 3_600_000)));
        new GoogleSecretManagerSource(settings(), () -> token).get(NAME, null);
        assertEquals("Bearer invented-token", authorizations.getLast());
        source().get(NAME, null);
        assertEquals("null", authorizations.getLast());
    }

    @Test
    void theSameValueGivesTheSameKeysAsTheOtherSources() {
        versions.put("3", V1);
        final RunKeys fromGoogle = RunKeys.derive(settings(), source().get(NAME, null));
        final RunKeys fromAws = RunKeys.derive(FakeSecrets.ARN, new MasterSecret(V1.getBytes(StandardCharsets.UTF_8),
                "a-version-id"));
        assertEquals(fromAws.fpe().getKey(), fromGoogle.fpe().getKey());
        assertEquals(fromAws.hmac().getKey(), fromGoogle.hmac().getKey());
        assertEquals(fromAws.shiftKey(), fromGoogle.shiftKey());
        assertEquals(new KeyPin(null, null, "3", fromAws.pin().fingerprint(), NAME), fromGoogle.pin());
        final String json = new String(Json.write(fromGoogle.pin()), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"gcp_secret\":\"" + NAME + "\"") && !json.contains("secret_arn"), json);
        assertEquals(fromGoogle.pin(), Json.read(json.getBytes(StandardCharsets.UTF_8), KeyPin.class));
    }

    @Test
    void errorsGiveTheStatusWithoutAValue() {
        versions.put("1", V1);
        final String missing = assertThrows(ConfigException.class, () -> source().get(NAME, "7")).getMessage();
        assertEquals("Could not read the pseudonymization secret " + NAME + " (version 7): 404 NOT_FOUND.", missing);
        server.corrupt = true;
        final String corrupted = assertThrows(ConfigException.class, () -> source().get(NAME, "1")).getMessage();
        assertTrue(corrupted.contains("does not match its checksum"), corrupted);
        assertFalse(corrupted.contains(V1), corrupted);
        server.close();
        final String unreachable = assertThrows(ConfigException.class, () -> source().get(NAME, "1")).getMessage();
        assertTrue(unreachable.startsWith("Could not reach Secret Manager"), unreachable);
    }

    @Test
    void aPinnedVersionMustBeANumber() {
        // A pinned version is read from run.json in the bucket.
        for (final String version : new String[]{"latest", "0", "1/../../other", "-1", "v1", ""}) {
            final String message = assertThrows(ConfigException.class, () -> source().get(NAME, version),
                    version).getMessage();
            assertTrue(message.contains("is not a Secret Manager version number"), message);
        }
        assertEquals(List.of(), paths, "nothing was requested");
    }

    @Test
    void aResponseWithoutAVersionOrDataIsRefused() {
        assertThrows(ConfigException.class, () -> GoogleSecretManagerSource.secret("x",
                "{\"name\":\"projects/p/secrets/s\",\"payload\":{\"data\":\"AA==\"}}".getBytes(StandardCharsets.UTF_8)));
        assertThrows(ConfigException.class, () -> GoogleSecretManagerSource.secret("x",
                "{\"name\":\"projects/p/secrets/s/versions/1\",\"payload\":{}}".getBytes(StandardCharsets.UTF_8)));
        assertThrows(ConfigException.class, () -> GoogleSecretManagerSource.secret("x",
                "not json".getBytes(StandardCharsets.UTF_8)));
        // Without a checksum the data is taken as it is.
        assertArrayEquals(new byte[]{0}, GoogleSecretManagerSource.secret("x",
                "{\"name\":\"projects/p/secrets/s/versions/1\",\"payload\":{\"data\":\"AA==\"}}"
                        .getBytes(StandardCharsets.UTF_8)).value());
    }

}
