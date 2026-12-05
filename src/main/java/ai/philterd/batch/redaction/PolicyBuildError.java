/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.redaction;

import ai.philterd.phileas.policy.InvalidPolicyPatternException;

import java.util.regex.PatternSyntaxException;

/**
 * Why Phileas could not build a policy's filters, for the log. Building reads no document, so its messages name the
 * policy's settings, which the user needs to see, and are logged, except a regular expression: Phileas quotes the
 * pattern, and a slow pattern's failure quotes part of it, and a pattern can hold a literal value. Those parts are
 * cut. A pattern error whose wording is not recognized is reported without its message.
 */
public final class PolicyBuildError {

    /** Where Phileas's pattern errors quote the whole pattern. */
    static final String PATTERN_SUFFIX = ". Pattern: ";

    /** Where a slow pattern's failure quotes the part of the pattern it repeated. */
    static final String CANARY_QUOTE = " characters of \"";

    private PolicyBuildError() {
    }

    /** The message to log for a failure to build the policy's filters. */
    public static String describe(final Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof InvalidPolicyPatternException) {
                return pattern(t.getMessage());
            }
            if (t instanceof PatternSyntaxException e) {
                return "A regular expression in the policy is not valid: " + e.getDescription()
                        + ". The pattern is not logged.";
            }
        }
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        final String message = root.getMessage();
        return message == null || message.isBlank() ? root.getClass().getName() : message;
    }

    private static String pattern(final String message) {
        final int suffix = message == null ? -1 : message.indexOf(PATTERN_SUFFIX);
        if (suffix < 0) {
            return "A regular expression in the policy is not valid, or is too slow. The pattern is not logged.";
        }
        String kept = message.substring(0, suffix);
        final int canary = kept.indexOf(CANARY_QUOTE);
        if (canary >= 0) {
            kept = kept.substring(0, canary + " characters".length());
        }
        return kept + ". The pattern is not logged.";
    }

}
