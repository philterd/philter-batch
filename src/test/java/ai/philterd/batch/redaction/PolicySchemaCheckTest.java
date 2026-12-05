/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.redaction;

import ai.philterd.batch.Fixtures;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicySchemaCheckTest {

    private static JsonObject json(final String policy) {
        return JsonParser.parseString(policy).getAsJsonObject();
    }

    private static String refused(final String policy) {
        return assertThrows(PolicyException.class, () -> PolicySchemaCheck.check(json(policy))).getMessage();
    }

    private static String ssn(final String strategy) {
        return "{\"identifiers\":{\"ssn\":{\"ssnFilterStrategies\":[" + strategy + "]}}}";
    }

    @Test
    void theExamplesAndFixturesMatch() throws Exception {
        for (final String example : new String[]{"examples/policy.json", "examples/policy-consistent.json"}) {
            PolicySchemaCheck.check(json(Files.readString(Path.of(example))));
        }
        // A top-level name, which Phileas ignores and policies from Philter carry, is allowed.
        PolicySchemaCheck.check(json(Fixtures.REGEX_POLICY));
    }

    @Test
    void aShiftKeyWithoutItsKeyMatches() {
        // Philter Batch sets the key from the secret, and refuses one in the policy before this check.
        final String policy = """
                {"identifiers":{"ssn":{},"date":{"dateFilterStrategies":[{"strategy":"SHIFT",
                  "shiftKey":{"filter":"ssn","minDays":1,"maxDays":365}}]}}}
                """;
        PolicySchemaCheck.check(json(policy));
        // The check does not change the policy it is given.
        final JsonObject given = json(policy);
        PolicySchemaCheck.check(given);
        assertEquals(json(policy), given);
        // A shiftKey missing what Philter Batch does not set is still refused.
        assertTrue(refused(policy.replace("\"filter\":\"ssn\",", "")).contains(
                "/identifiers/date/dateFilterStrategies/0/shiftKey needs filter"));
    }

    @Test
    void eachErrorNamesTheSettingAndTheRuleWithoutTheValue() {
        String message = refused(ssn("{\"strategy\":\"HMAC_SHA256_REPLACE\",\"hmacLength\":8}"));
        assertTrue(message.startsWith("The policy does not match the redaction policy schema "
                + PolicySchemaCheck.version() + ":"), message);
        assertTrue(message.contains("/identifiers/ssn/ssnFilterStrategies/0/hmacLength is less than 16"), message);

        message = refused(ssn("{\"strategy\":\"HMAC_SHA256_REPLACE\",\"hmacFormat\":\"[%t] an invented secret\"}"));
        assertTrue(message.contains("/identifiers/ssn/ssnFilterStrategies/0/hmacFormat does not match \"%h\""), message);
        assertFalse(message.contains("an invented secret"), message);

        message = refused(ssn("{\"strategy\":\"HMAC_SHA256_REPLACE\",\"hmacFormat\":\"%h %v\"}"));
        assertTrue(message.contains("/identifiers/ssn/ssnFilterStrategies/0/hmacFormat matches a form the schema "
                + "forbids"), message);

        message = refused(ssn("{\"strategy\":\"HMAC_SHA256_REPLACE\",\"hmacLength\":\"an invented secret\"}"));
        assertTrue(message.contains("/identifiers/ssn/ssnFilterStrategies/0/hmacLength is not of type \"integer\""),
                message);
        assertFalse(message.contains("an invented secret"), message);

        // A misspelled setting is named where the schema defines every setting, as for a date strategy. Most
        // filters' strategies allow settings the schema does not define, so a misspelling there is not found.
        message = refused("{\"identifiers\":{\"date\":{\"dateFilterStrategies\":[{\"strategy\":\"SHIFT\","
                + "\"shiftDayz\":3}]}}}");
        assertTrue(message.contains("/identifiers/date/dateFilterStrategies/0 has shiftDayz, which the schema does "
                + "not define"), message);
        PolicySchemaCheck.check(json(ssn("{\"strategy\":\"REDACT\",\"hmacLenght\":16}")));

        // A setting allowed only with others is named once, not as each branch of the rule it breaks.
        message = refused(ssn("{\"strategy\":\"REDACT\",\"hmacLength\":16}"));
        assertEquals(2, message.lines().count(), message);
        assertTrue(message.contains("/identifiers/ssn/ssnFilterStrategies/0/hmacLength is not allowed with the "
                + "strategy's other settings (see hmacLength in the schema)"), message);
        message = refused("{\"identifiers\":{\"ssn\":{},\"date\":{\"dateFilterStrategies\":[{\"strategy\":\"REDACT\","
                + "\"shiftKey\":{\"filter\":\"ssn\",\"minDays\":1,\"maxDays\":3}}]}}}");
        assertTrue(message.contains("/identifiers/date/dateFilterStrategies/0/shiftKey is not allowed with the "
                + "strategy's other settings"), message);

        message = refused("{\"name\":\"x\",\"identifers\":{}}");
        assertTrue(message.contains("The policy has identifers, which the schema does not define"), message);
    }

    @Test
    void longListsAreCut() {
        final StringBuilder strategies = new StringBuilder();
        for (int i = 0; i < PolicySchemaCheck.MAX_ERRORS + 3; i++) {
            strategies.append(i == 0 ? "" : ",").append("{\"strategy\":\"SHIFT\",\"typo").append(i).append("\":1}");
        }
        final String message = refused("{\"identifiers\":{\"date\":{\"dateFilterStrategies\":[" + strategies + "]}}}");
        assertEquals(PolicySchemaCheck.MAX_ERRORS + 2, message.lines().count(), message);
        assertTrue(message.endsWith("and 3 more."), message);
    }

    @Test
    void aRunsStoredPolicyIsNotCheckedAgain() {
        // Accepted by Phileas, which ignores the misspelling, and not by the schema: a run started before the check
        // still finishes.
        final byte[] policy = "{\"identifiers\":{\"date\":{\"dateFilterStrategies\":[{\"strategy\":\"SHIFT\",\"shiftDayz\":3}]}}}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThrows(PolicyException.class, () -> LoadedPolicy.load(policy, Path.of("/nonexistent")));
        LoadedPolicy.loadStored(policy, Path.of("/nonexistent"));
    }

}
