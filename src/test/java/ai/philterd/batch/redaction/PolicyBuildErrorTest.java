/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.redaction;

import ai.philterd.phileas.policy.InvalidPolicyPatternException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Every pattern and name is invented. */
class PolicyBuildErrorTest {

    /** What building the policy's filters with Phileas gives, described. */
    private static String built(final String policy) {
        final Exception e = assertThrows(Exception.class, () -> new PhileasRedactor(
                LoadedPolicy.loadStored(policy.getBytes(StandardCharsets.UTF_8), Path.of("/nonexistent")),
                LoadedPolicy.phileasConfiguration(List.of())));
        return PolicyBuildError.describe(e);
    }

    @Test
    void anInvalidPatternGivesItsFilterAndReasonWithoutThePattern() {
        final String message = built("""
                {"identifiers":{"identifiers":[{"classification":"invented","pattern":"(Avery Example"}]}}
                """);
        assertEquals("The identifier 'invented' pattern is not a valid regular expression: Unclosed group. The "
                + "pattern is not logged.", message);

        final String ignored = built("""
                {"identifiers":{},"ignoredPatterns":[{"name":"invented","pattern":"[Avery"}]}
                """);
        assertEquals("The ignored pattern 'invented' on the policy is not a valid regular expression: Unclosed "
                + "character class. The pattern is not logged.", ignored);
    }

    @Test
    void aSlowPatternGivesItsFilterWithoutThePartOfThePatternItRepeated() {
        final String policy = """
                {"identifiers":{"identifiers":[{"classification":"invented","pattern":"(q+)+!"}]}}
                """;
        // Phileas repeats a character of the pattern until it is too slow, and quotes it, and the pattern.
        final Exception e = assertThrows(Exception.class, () -> new PhileasRedactor(
                LoadedPolicy.loadStored(policy.getBytes(StandardCharsets.UTF_8), Path.of("/nonexistent")),
                LoadedPolicy.phileasConfiguration(List.of())));
        assertEquals(true, e.getMessage().contains(" characters of \"q\". Pattern: (q+)+!"), e.getMessage());
        final String message = PolicyBuildError.describe(e);
        assertFalse(message.contains("\"q\"") || message.contains("(q+)"), message);
        assertEquals(true, Pattern.matches("The identifier 'invented' pattern exceeded the \\d+ ms budget on \\d+ "
                + "characters\\. The pattern is not logged\\.", message), message);
    }

    @Test
    void anotherRefusalIsGivenAsPhileasWordsIt() {
        assertEquals("The tabular column rule for header 'Notes' names filter 'person', which is not defined in "
                + "identifiers.", built("""
                {"identifiers":{"ssn":{}},"tabular":{"sheets":[{"columns":[
                  {"header":"Notes","action":"filter","filters":["person"]}]}]}}
                """));
    }

    @Test
    void unrecognizedPatternErrorsAreReportedWithoutTheirMessage() {
        // Phileas's wording changed: nothing of the message is given, since where the pattern is is not known.
        assertEquals("A regular expression in the policy is not valid, or is too slow. The pattern is not logged.",
                PolicyBuildError.describe(new InvalidPolicyPatternException("The pattern (Avery is bad")));
        // A pattern Java refused outside Phileas's check: its description only, which does not quote the pattern.
        final PatternSyntaxException raw = assertThrows(PatternSyntaxException.class, () -> Pattern.compile("(Avery"));
        assertEquals("A regular expression in the policy is not valid: Unclosed group. The pattern is not logged.",
                PolicyBuildError.describe(new RuntimeException(raw.toString(), raw)));
    }

    @Test
    void aWrappedFailureGivesItsCausesMessageOrClass() {
        assertEquals("The policy's model is not readable.", PolicyBuildError.describe(
                new RuntimeException("wrapped", new IllegalStateException("The policy's model is not readable."))));
        assertEquals("java.lang.IllegalStateException", PolicyBuildError.describe(new IllegalStateException()));
    }

}
