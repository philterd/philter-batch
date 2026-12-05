/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.redaction;

import ai.philterd.batch.Fixtures;
import ai.philterd.phileas.policy.FPE;
import ai.philterd.phileas.policy.InvalidPolicyEnvironmentException;
import ai.philterd.phileas.policy.PolicyEnvironment;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicyStrategiesTest {

    private static PolicyStrategies of(final String json) {
        return PolicyStrategies.of(JsonParser.parseString(json).getAsJsonObject());
    }

    @Test
    void loadingAPolicyRestrictsThePolicyEnvironmentToNone() {
        LoadedPolicy.load(Fixtures.REGEX_POLICY.getBytes(StandardCharsets.UTF_8), Path.of("/tmp"));
        assertFalse(PolicyEnvironment.isAllowed("HOME"));
        assertFalse(PolicyEnvironment.isAllowed("PATH"));
        assertThrows(InvalidPolicyEnvironmentException.class, () -> new FPE("env:HOME", null).getKey());
    }

    /** Column rules for Excel and CSV, keyed and warned about as strategies under identifiers are. */
    static final String TABULAR_POLICY = """
            {"identifiers":{"emailAddress":{}},
             "tabular":{"sheets":[{"headerRows":1,"unlistedColumns":"identifiers",
               "columns":[{"header":"SSN","action":"redact","strategies":[{"strategy":"HMAC_SHA256_REPLACE"}]},
                          {"header":"Card","action":"redact","strategies":[{"strategy":"LAST_4"}]}]}]}}
            """;

    @Test
    void findsKeyedAndRiskyStrategiesInColumnRules() {
        final PolicyStrategies strategies = of(TABULAR_POLICY);
        assertTrue(strategies.needsKey());
        assertEquals(java.util.Set.of("HMAC_SHA256_REPLACE"), strategies.keyed());
        assertEquals(List.of("LAST_4"), strategies.warnings().stream().map(ai.philterd.batch.run.Formats.PolicyWarning::strategy).toList());
        assertTrue(strategies.warnings().getFirst().where().startsWith("tabular.sheets[0].columns[1]"),
                strategies.warnings().getFirst().where());
    }

    @Test
    void aCsvColumnRuleGetsTheRunsHmacKey() throws Exception {
        final LoadedPolicy policy = LoadedPolicy.load(TABULAR_POLICY.getBytes(StandardCharsets.UTF_8),
                Path.of("/nonexistent"));
        final ai.philterd.batch.keys.RunKeys keys = ai.philterd.batch.keys.RunKeys.derive(
                "arn:aws:secretsmanager:us-east-1:000000000000:secret:x", new ai.philterd.batch.keys.MasterSecret(
                        "an invented secret for the column rule test, over 32 bytes".getBytes(StandardCharsets.UTF_8),
                        "v1"));
        policy.applyKeys(keys);
        final TextRedactor.DocumentRedaction r = new PhileasRedactor(policy, LoadedPolicy.phileasConfiguration(List.of()))
                .redactDocument(ai.philterd.batch.run.DocumentType.CSV,
                        "Name,SSN,Card\nAvery,123-45-6789,4111111111111111\n".getBytes(StandardCharsets.UTF_8), false);
        final String csv = new String(r.document(), StandardCharsets.UTF_8);
        final javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(keys.hmac().getKeyAsWritten().getBytes(StandardCharsets.UTF_8),
                "HmacSHA256"));
        // A column rule has no filter type, so the cell is hashed as found, not as an SSN's digits.
        final String asFound = java.util.HexFormat.of().formatHex(mac.doFinal("123-45-6789".getBytes(StandardCharsets.UTF_8)));
        final String digits = java.util.HexFormat.of().formatHex(mac.doFinal("123456789".getBytes(StandardCharsets.UTF_8)));
        assertTrue(csv.contains(asFound), csv + " / as found " + asFound + " / digits " + digits);
        assertFalse(csv.contains("123-45-6789"), csv);
    }

    @Test
    void findsKeyedAndRiskyStrategiesAnywhereInTheIdentifiers() {
        final PolicyStrategies strategies = of("""
                {"identifiers":{
                  "ssn":{"ssnFilterStrategies":[{"strategy":"REDACT"},{"strategy":"HASH_SHA256_REPLACE","salt":true}]},
                  "phEyes":[{"phEyeFilterStrategies":[{"strategy":"MASK","fallbackStrategy":"CRYPTO_REPLACE"}]}],
                  "dictionaries":[{"customDictionaryFilterStrategies":[{"strategy":"FPE_ENCRYPT_REPLACE"}]}]}}
                """);
        assertTrue(strategies.needsKey());
        assertEquals(java.util.Set.of("CRYPTO_REPLACE", "FPE_ENCRYPT_REPLACE"), strategies.keyed());
        // A salted hash is not warned about; a fallback strategy is.
        assertEquals(List.of("CRYPTO_REPLACE identifiers.phEyes[0].phEyeFilterStrategies[0]"),
                strategies.warnings().stream().map(w -> w.strategy() + " " + w.where()).toList());

        final PolicyStrategies plain = of(Fixtures.REGEX_POLICY);
        assertFalse(plain.needsKey());
        assertTrue(plain.warnings().isEmpty());
        // Empty key blocks are allowed: they hold no key.
        PolicyStrategies.refuseKeys(JsonParser.parseString("{\"fpe\":{},\"crypto\":null,\"identifiers\":{}}")
                .getAsJsonObject());
        assertThrows(PolicyException.class, () -> PolicyStrategies.refuseKeys(JsonParser.parseString(
                "{\"crypto\":\"x\",\"identifiers\":{}}").getAsJsonObject()));
    }

    @Test
    void aShiftKeyNeedsTheSecretAndMayNotHoldAKey() {
        final String policy = """
                {"identifiers":{"ssn":{},"date":{"dateFilterStrategies":[{"strategy":"SHIFT",
                  "shiftKey":{"filter":"ssn","minDays":1,"maxDays":365%s}}]}}}
                """;
        final PolicyStrategies strategies = of(policy.formatted(""));
        assertTrue(strategies.needsKey());
        assertEquals(java.util.Set.of(PolicyStrategies.KEYED_SHIFT), strategies.keyed());
        assertTrue(strategies.warnings().isEmpty());
        PolicyStrategies.refuseKeys(JsonParser.parseString(policy.formatted("")).getAsJsonObject());
        for (final String key : List.of("\"an invented key\"", "\"env:HOME\"", "\"${HOME}\"", "\"\"")) {
            final PolicyException e = assertThrows(PolicyException.class, () -> PolicyStrategies.refuseKeys(
                    JsonParser.parseString(policy.formatted(",\"key\":" + key)).getAsJsonObject()));
            assertTrue(e.getMessage().startsWith(
                    "The policy sets identifiers.date.dateFilterStrategies[0].shiftKey.key."), e.getMessage());
        }
        // A random or fixed SHIFT needs no key.
        assertFalse(of("""
                {"identifiers":{"date":{"dateFilterStrategies":[{"strategy":"SHIFT","shiftRandom":true}]}}}
                """).needsKey());
        assertFalse(of("""
                {"identifiers":{"date":{"dateFilterStrategies":[{"strategy":"SHIFT","shiftDays":10,"shiftKey":null}]}}}
                """).needsKey());
    }

    /** Phileas's offset recipe, apart from its code: HMAC-SHA256 of the identifier, first 8 bytes, 1 to 365 days. */
    private static String shifted(final String key, final String digits, final String date) throws Exception {
        final javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        final java.math.BigInteger n = new java.math.BigInteger(1,
                java.util.Arrays.copyOf(mac.doFinal(digits.getBytes(StandardCharsets.UTF_8)), 8));
        final java.math.BigInteger w = java.math.BigInteger.valueOf(365);
        final long offset = 1 + n.mod(w).longValueExact();
        final java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("MM/dd/yyyy");
        return java.time.LocalDate.parse(date, f).plusDays(n.divide(w).testBit(0) ? -offset : offset).format(f);
    }

    @Test
    void csvRowsAndFilterColumnsGetTheRunsShiftKey() throws Exception {
        final LoadedPolicy policy = LoadedPolicy.load("""
                {"identifiers":{"ssn":{"ssnFilterStrategies":[{"strategy":"REDACT"}]},
                  "date":{"dateFilterStrategies":[{"strategy":"SHIFT",
                    "shiftKey":{"filter":"ssn","minDays":1,"maxDays":365}}]}},
                 "tabular":{"sheets":[{"headerRows":1,"unlistedColumns":"identifiers",
                   "columns":[{"header":"Visit","action":"filter","filters":["ssn","date"]}]}]}}
                """.getBytes(StandardCharsets.UTF_8), Path.of("/nonexistent"));
        final ai.philterd.batch.keys.RunKeys keys = ai.philterd.batch.keys.RunKeys.derive(
                "arn:aws:secretsmanager:us-east-1:000000000000:secret:x", new ai.philterd.batch.keys.MasterSecret(
                        "an invented secret for the shift key test, over 32 bytes".getBytes(StandardCharsets.UTF_8),
                        "v1"));
        policy.applyKeys(keys);
        final TextRedactor.DocumentRedaction r = new PhileasRedactor(policy, LoadedPolicy.phileasConfiguration(List.of()))
                .redactDocument(ai.philterd.batch.run.DocumentType.CSV, """
                        SSN,Seen,Visit
                        123-45-6710,03/15/2020,Seen 04/01/2020
                        123-45-6711,03/15/2020,Seen 04/01/2020
                        """.getBytes(StandardCharsets.UTF_8), false);
        final String csv = new String(r.document(), StandardCharsets.UTF_8);
        // Each row is a unit: its dates, in an unlisted column and in a filter column, move by its own SSN's offset.
        final String key = keys.shiftKey();
        assertTrue(csv.contains(shifted(key, "123456710", "03/15/2020") + ",Seen " + shifted(key, "123456710", "04/01/2020")), csv);
        assertTrue(csv.contains(shifted(key, "123456711", "03/15/2020") + ",Seen " + shifted(key, "123456711", "04/01/2020")), csv);
        assertFalse(csv.contains("03/15/2020") || csv.contains("04/01/2020") || csv.contains("123-45-67"), csv);
    }

}
