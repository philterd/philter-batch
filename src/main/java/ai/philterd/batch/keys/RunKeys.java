/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.keys;

import ai.philterd.batch.config.ConfigException;
import ai.philterd.batch.config.RunConfig;
import ai.philterd.batch.redaction.LoadedPolicy;
import ai.philterd.batch.run.Formats.KeyPin;
import ai.philterd.batch.run.Formats.RunSettings;
import ai.philterd.batch.run.Json;
import ai.philterd.batch.run.RunLayout;
import ai.philterd.batch.store.ObjectStore;
import ai.philterd.phileas.policy.Crypto;
import ai.philterd.phileas.policy.FPE;
import ai.philterd.phileas.policy.Hmac;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Optional;

/**
 * A run's keys, derived from one version of the pseudonymization secret with HKDF-SHA256 (RFC 5869), each with its
 * own {@code info} label and no salt, so the same secret version always gives the same keys:
 * <ul>
 *   <li>{@code philter-batch/v1/fpe-key}: 32 bytes, the FF3-1 key ({@code FPE_ENCRYPT_REPLACE}).</li>
 *   <li>{@code philter-batch/v1/fpe-tweak}: 7 bytes, the FF3-1 tweak.</li>
 *   <li>{@code philter-batch/v1/crypto-key}: 32 bytes, the AES-256 key ({@code CRYPTO_REPLACE}).</li>
 *   <li>{@code philter-batch/v1/hmac-key}: 32 bytes, whose hex is the HMAC-SHA256 key ({@code HMAC_SHA256_REPLACE}).</li>
 *   <li>{@code philter-batch/v1/shift-key}: 32 bytes, whose hex is the key of a date filter's {@code shiftKey}. It must
 *   differ from the HMAC key: a token under the same key would reveal an identifier's date offset.</li>
 *   <li>{@code philter-batch/v1/fingerprint}: 32 bytes, recorded in {@code run.json} to check the key with.</li>
 * </ul>
 * Phileas takes keys as hex. {@link #toString()} leaves every key out.
 */
public final class RunKeys {

    /** The shortest secret value accepted. */
    public static final int MIN_SECRET_BYTES = 32;

    static final String LABEL = "philter-batch/v1/";

    private final String fpeKey;
    private final String fpeTweak;
    private final String cryptoKey;
    private final String hmacKey;
    private final String shiftKey;
    private final KeyPin pin;

    private RunKeys(final String fpeKey, final String fpeTweak, final String cryptoKey, final String hmacKey,
                    final String shiftKey, final KeyPin pin) {
        this.fpeKey = fpeKey;
        this.fpeTweak = fpeTweak;
        this.cryptoKey = cryptoKey;
        this.hmacKey = hmacKey;
        this.shiftKey = shiftKey;
        this.pin = pin;
    }

    /** The keys of a Secrets Manager secret's version. */
    public static RunKeys derive(final String secretArn, final MasterSecret secret) {
        return derive(new KeyPin(secretArn, null, secret.versionId(), null, null, null), secret);
    }

    /** The keys of a version of the deployment's secret. */
    public static RunKeys derive(final RunConfig.Pseudonymization settings, final MasterSecret secret) {
        return derive(new KeyPin(settings.aws() ? settings.secretArn() : null, settings.kubernetesSecret(),
                secret.versionId(), null, settings.gcpSecret(), settings.azureSecret()), secret);
    }

    /** The keys of the version, pinned to the secret {@code which} names. */
    private static RunKeys derive(final KeyPin which, final MasterSecret secret) {
        final String described = which.describe();
        if (secret.value().length < MIN_SECRET_BYTES) {
            throw new ConfigException("The pseudonymization secret " + described + " (version " + secret.versionId()
                    + ") holds " + secret.value().length + " bytes; it needs a random value of at least "
                    + MIN_SECRET_BYTES + ".");
        }
        final HexFormat hex = HexFormat.of();
        return new RunKeys(hex.formatHex(derive(secret.value(), "fpe-key", 32)),
                hex.formatHex(derive(secret.value(), "fpe-tweak", 7)),
                hex.formatHex(derive(secret.value(), "crypto-key", 32)),
                hex.formatHex(derive(secret.value(), "hmac-key", 32)),
                hex.formatHex(derive(secret.value(), "shift-key", 32)),
                new KeyPin(which.secretArn(), which.kubernetesSecret(), secret.versionId(),
                        hex.formatHex(derive(secret.value(), "fingerprint", 32)), which.gcpSecret(),
                        which.azureSecret()));
    }

    static byte[] derive(final byte[] secret, final String label, final int length) {
        return Hkdf.derive(secret, null, (LABEL + label).getBytes(StandardCharsets.US_ASCII), length);
    }

    /** The secret version these keys come from, and their fingerprint. */
    public KeyPin pin() {
        return pin;
    }

    /** The policy's {@code fpe} block. */
    public FPE fpe() {
        return new FPE(fpeKey, fpeTweak);
    }

    /** The policy's {@code crypto} block. Phileas's AES-GCM uses a random nonce per value, not an IV. */
    public Crypto crypto() {
        return new Crypto(cryptoKey, null);
    }

    /**
     * The policy's {@code hmac} block. Phileas uses the key's text as UTF-8 bytes, so the HMAC key is the 64 lowercase
     * hex characters of the derived bytes, not the bytes themselves.
     */
    public Hmac hmac() {
        return new Hmac(hmacKey);
    }

    /**
     * The key of a date filter's {@code shiftKey}. Like the HMAC key, Phileas uses its text as UTF-8 bytes, so it is the
     * 64 lowercase hex characters of the derived bytes.
     */
    public String shiftKey() {
        return shiftKey;
    }

    @Override
    public String toString() {
        return "RunKeys[" + pin + "]";
    }

    /** Refuses a policy that needs a key when the run has no pseudonymization secret. */
    public static void requireSecret(final RunConfig config, final LoadedPolicy policy) {
        if (policy.strategies().needsKey() && !config.pseudonymization().configured()) {
            throw new ConfigException("The policy uses " + String.join(" and ", policy.strategies().keyed())
                    + (policy.strategies().keyed().size() == 1 ? ", which needs" : ", which need")
                    + " a key, and the deployment has no pseudonymization secret (pseudonymization."
                    + "secret_arn, gcp_secret, azure_secret, or kubernetes_secret outside the clouds; see "
                    + "docs/docs/configuration.md).");
        }
    }

    /**
     * The keys for a run's inventory: the version already pinned in {@code run.json} when the run was inventoried
     * before, else the secret's current version, which the inventory then pins. Null when the policy needs no key.
     */
    public static RunKeys forInventory(final ObjectStore store, final RunConfig config, final LoadedPolicy policy) {
        if (!policy.strategies().needsKey()) {
            return null;
        }
        requireSecret(config, policy);
        final RunLayout layout = new RunLayout(config);
        final Optional<KeyPin> pinned = store.get(layout.bucket(), layout.settings())
                .map(o -> Json.read(o.data(), RunSettings.class).key());
        if (pinned.isPresent()) {
            return forPin(config, pinned.get());
        }
        // A retry keyed from its source run's secret version gives each value the replacement the source gave it,
        // so the two runs' output agrees. Another secret, or a source without keys, gives the current version.
        if (config.retryOf() != null) {
            final RunLayout source = new RunLayout(config.output().bucket(), config.output().prefix(),
                    config.retryOf().runId());
            final Optional<KeyPin> sourcePin = store.get(source.bucket(), source.settings())
                    .map(o -> Json.read(o.data(), RunSettings.class).key());
            if (sourcePin.isPresent() && names(sourcePin.get(), config.pseudonymization())) {
                try {
                    return forPin(config, sourcePin.get());
                } catch (final ConfigException e) {
                    throw new ConfigException("A retry is keyed from the secret version its source run "
                            + config.retryOf().runId() + " was keyed from (" + sourcePin.get().versionId()
                            + "), and it cannot be used: " + e.getMessage(), e);
                }
            }
        }
        return derive(config.pseudonymization(), Secrets.current(config.pseudonymization()));
    }

    /** Whether a pin is of the deployment's secret. */
    private static boolean names(final KeyPin pin, final RunConfig.Pseudonymization settings) {
        return settings.configured()
                && java.util.Objects.equals(settings.aws() ? settings.secretArn() : null, pin.secretArn())
                && java.util.Objects.equals(settings.kubernetesSecret(), pin.kubernetesSecret())
                && java.util.Objects.equals(settings.gcpSecret(), pin.gcpSecret())
                && java.util.Objects.equals(settings.azureSecret(), pin.azureSecret());
    }

    /**
     * The keys of a run's pinned secret version, checked against the pinned fingerprint. Refuses, before anything
     * is redacted, a deployment that now names another secret, a version that cannot be read, and a value that does
     * not give the pinned fingerprint.
     */
    public static RunKeys forPin(final RunConfig config, final KeyPin pin) {
        if (!names(pin, config.pseudonymization())) {
            throw new ConfigException("Run " + config.runId() + " was started with the pseudonymization secret "
                    + pin.describe() + ", and its configuration now names "
                    + (config.pseudonymization().configured() ? config.pseudonymization().describe() : "none")
                    + ". Its keys cannot change during a run.");
        }
        final MasterSecret secret = Secrets.get(config.pseudonymization(), Secrets.secretId(config.pseudonymization()),
                pin.versionId());
        if (!pin.versionId().equals(secret.versionId())) {
            throw new ConfigException("The secret store returned version " + secret.versionId() + " of the "
                    + "pseudonymization secret, not version " + pin.versionId() + ", which run " + config.runId()
                    + " was started with.");
        }
        final RunKeys keys = derive(config.pseudonymization(), secret);
        if (!keys.pin().fingerprint().equals(pin.fingerprint())) {
            throw new ConfigException("Version " + pin.versionId() + " of the pseudonymization secret does not give "
                    + "the key run " + config.runId() + " was started with (its fingerprint differs). Stopping "
                    + "before anything is redacted.");
        }
        return keys;
    }

}
