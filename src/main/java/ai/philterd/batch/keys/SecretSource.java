/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.keys;

/** Where the pseudonymization secret is read from: AWS Secrets Manager, or a fake in tests. */
public interface SecretSource {

    /**
     * Reads a version of a secret.
     * @param secretId The secret: a Secrets Manager secret's ARN, or a Kubernetes Secret's name.
     * @param versionId The version, or null for the current one ({@code AWSCURRENT}, or the key {@code current}
     *                  names).
     */
    MasterSecret get(String secretId, String versionId);

}
