/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.redaction;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Checks a policy against the redaction policy schema that Phileas ships (from PhiSQL), so a policy Phileas would
 * refuse for a setting the schema describes, such as an {@code hmacLength} out of range or an {@code hmacFormat}
 * without {@code %h}, is refused by {@code set-policy} and the inventory with the setting's location, rather than
 * when a worker builds its filters.
 *
 * <p>Two differences from the schema are allowed, as Philter Batch's own: a top-level {@code name}, which Phileas
 * ignores and policies from Philter carry, and a {@code shiftKey} without its {@code key}, which Philter Batch sets
 * from the pseudonymization secret (a policy holding one is refused before this check).
 *
 * <p>Each error names the setting's location in the policy and the schema rule it breaks. Messages are built from
 * the location and the rule only, never from the policy's value, since a policy can hold sensitive terms. The name
 * of a property the schema does not define is given.
 */
public final class PolicySchemaCheck {

    /** The most errors listed in one refusal. */
    static final int MAX_ERRORS = 10;

    private static final Schema SCHEMA = load();

    private PolicySchemaCheck() {
    }

    private static Schema load() {
        final JsonNode schema = new ObjectMapper().readTree(ai.philterd.phisql.PolicySchema.getSchema());
        final SpecificationVersion version = SpecificationVersion.fromSchemaNode(schema)
                .orElseThrow(() -> new IllegalStateException("The policy schema does not declare a known $schema."));
        return SchemaRegistry.withDefaultDialect(version).getSchema(schema);
    }

    /** The schema version checked against. */
    public static String version() {
        return ai.philterd.phisql.PolicySchema.getSupportedSchemaVersion();
    }

    /** Refuses a policy that does not match the schema, listing where. */
    public static void check(final JsonObject policy) {
        final JsonObject copy = policy.deepCopy();
        copy.remove("name");
        fillShiftKeys(copy);
        final List<Error> errors = SCHEMA.validate(copy.toString(), InputFormat.JSON);
        if (errors.isEmpty()) {
            return;
        }
        // One setting can break a rule in several ways, such as each branch of a dependent schema: list it once.
        final java.util.Set<String> lines = new java.util.LinkedHashSet<>();
        errors.forEach(e -> lines.add(describe(e)));
        final StringBuilder message = new StringBuilder("The policy does not match the redaction policy schema "
                + version() + ":");
        lines.stream().limit(MAX_ERRORS).forEach(line -> message.append("\n  ").append(line));
        if (lines.size() > MAX_ERRORS) {
            message.append("\n  and ").append(lines.size() - MAX_ERRORS).append(" more.");
        }
        throw new PolicyException(message.toString());
    }

    /** Gives each {@code shiftKey} without a {@code key} a placeholder, as Philter Batch sets one later. */
    private static void fillShiftKeys(final JsonElement element) {
        if (element.isJsonArray()) {
            for (final JsonElement e : element.getAsJsonArray()) {
                fillShiftKeys(e);
            }
        } else if (element.isJsonObject()) {
            final JsonObject object = element.getAsJsonObject();
            final JsonElement shiftKey = object.get("shiftKey");
            if (shiftKey != null && shiftKey.isJsonObject() && !shiftKey.getAsJsonObject().has("key")) {
                shiftKey.getAsJsonObject().addProperty("key", "set-by-philter-batch");
            }
            for (final java.util.Map.Entry<String, JsonElement> e : object.entrySet()) {
                fillShiftKeys(e.getValue());
            }
        }
    }

    /** The location and the rule broken, without the value found there. */
    static String describe(final Error e) {
        final String path = e.getInstanceLocation() == null ? "" : e.getInstanceLocation().toString();
        final String evaluation = e.getEvaluationPath() == null ? "" : e.getEvaluationPath().toString();
        final int dependent = evaluation.indexOf("/dependentSchemas/");
        if (dependent >= 0) {
            // A setting allowed only with others, such as hmacLength only with HMAC_SHA256_REPLACE. Its branches
            // report other settings (strategy is not HMAC_SHA256_REPLACE, needs fallbackStrategy): name the setting.
            final String[] rest = evaluation.substring(dependent + "/dependentSchemas/".length()).split("/");
            final long into = java.util.Arrays.stream(rest).filter("properties"::equals).count();
            String object = path;
            for (long i = 0; i < into; i++) {
                object = object.substring(0, Math.max(0, object.lastIndexOf('/')));
            }
            return object + "/" + rest[0] + " is not allowed with the strategy's other settings (see " + rest[0]
                    + " in the schema)";
        }
        final String location = path.isEmpty() ? "The policy" : path;
        final String property = e.getProperty() == null ? "" : e.getProperty();
        final String rule = switch (e.getKeyword() == null ? "" : e.getKeyword()) {
            case "additionalProperties" -> "has " + property + ", which the schema does not define";
            case "required" -> "needs " + property;
            case "type" -> "is not of type " + e.getSchemaNode();
            case "enum" -> "is not one of " + e.getSchemaNode();
            case "const" -> "is not " + e.getSchemaNode();
            case "minimum" -> "is less than " + e.getSchemaNode();
            case "maximum" -> "is more than " + e.getSchemaNode();
            case "minLength" -> "is shorter than " + e.getSchemaNode() + " characters";
            case "maxLength" -> "is longer than " + e.getSchemaNode() + " characters";
            case "minItems" -> "has fewer than " + e.getSchemaNode() + " items";
            case "maxItems" -> "has more than " + e.getSchemaNode() + " items";
            case "pattern" -> "does not match " + e.getSchemaNode();
            case "not" -> "matches a form the schema forbids: " + e.getSchemaNode();
            default -> "breaks the schema's " + e.getKeyword() + " rule (" + e.getSchemaLocation() + ")";
        };
        return location + " " + rule;
    }

}
