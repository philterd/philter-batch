/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.keys;

import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.RunConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Reads the secret from a Kubernetes Secret mounted as a directory, for a deployment outside AWS. The Secret holds one
 * key per version (such as {@code v1} and {@code v2}), each a random value, and {@code current}, which names the
 * version in use. A version's value is its file's bytes, exactly. Messages never carry a value.
 */
public final class KubernetesSecretSource implements SecretSource {

    /** The key naming the version in use. */
    static final String CURRENT = "current";

    /** A version's key: letters, digits, dots, underscores, and hyphens, not starting with a dot. */
    static final Pattern VERSION = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]{0,62}");

    private final RunConfig.Pseudonymization settings;

    public KubernetesSecretSource(final RunConfig.Pseudonymization settings) {
        this.settings = settings;
    }

    @Override
    public MasterSecret get(final String secretId, final String versionId) {
        final Path directory = Path.of(settings.directory());
        String version = versionId;
        if (version == null) {
            try {
                version = Files.readString(directory.resolve(CURRENT), StandardCharsets.UTF_8).strip();
            } catch (final NoSuchFileException e) {
                throw new ConfigException("The pseudonymization secret (" + settings.describe() + ", mounted at "
                        + directory + ") has no key " + CURRENT + ": add one naming the version in use, such as v1.");
            } catch (final IOException e) {
                throw new ConfigException("Could not read the pseudonymization secret (" + settings.describe()
                        + ", mounted at " + directory + "): " + e.getClass().getSimpleName() + ".", e);
            }
        }
        // A pinned version comes from run.json in the bucket: refuse a name that is not a key, such as a path.
        if (!VERSION.matcher(version).matches() || version.equals(CURRENT)) {
            throw new ConfigException("The pseudonymization secret's version '" + version + "' is not a version's key "
                    + "(letters, digits, dots, underscores, and hyphens, not " + CURRENT + ").");
        }
        try {
            return new MasterSecret(Files.readAllBytes(directory.resolve(version)), version);
        } catch (final NoSuchFileException e) {
            throw new ConfigException("Could not read version " + version + " of the pseudonymization secret ("
                    + settings.describe() + ", mounted at " + directory + "): it has no key " + version + ".");
        } catch (final IOException e) {
            throw new ConfigException("Could not read version " + version + " of the pseudonymization secret ("
                    + settings.describe() + ", mounted at " + directory + "): " + e.getClass().getSimpleName()
                    + ".", e);
        }
    }

}
