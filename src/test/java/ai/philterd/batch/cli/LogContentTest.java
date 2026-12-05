/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.cli;

import ai.philterd.batch.ExitCodes;
import ai.philterd.batch.Fixtures;
import ai.philterd.batch.PhilterBatch;
import ai.philterd.batch.config.RunConfig;
import ai.philterd.batch.store.InMemoryObjectStore;
import ai.philterd.batch.store.ObjectStore;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Layout;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.WriterAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.Serializable;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The logs of a whole run, everything the AWS stack ships to CloudWatch Logs, hold no document text, detected value,
 * or input key. The run goes through every step with real Phileas and the shipped logging configuration, over inputs
 * that are redacted, quarantined, and rejected by a library, each holding the same invented values.
 */
class LogContentTest {

    /** Invented values, each in every input; none may reach a log line. */
    private static final List<String> VALUES = List.of("Quillfeather", "123-45-6789", "avery.quill@example.com",
            "Larkspur Avenue");

    private final Function<RunConfig.Store, ObjectStore> originalStore = Common.storeFactory;
    private final InMemoryObjectStore store = new InMemoryObjectStore();
    private final StringWriter logs = new StringWriter();
    private WriterAppender appender;

    @TempDir
    Path dir;

    @BeforeEach
    void setUp() {
        Common.storeFactory = s -> store;
        final LoggerContext context = (LoggerContext) LogManager.getContext(false);
        // The shipped layout (log4j2.xml's console appender), so every field a log line carries is checked.
        final Layout<? extends Serializable> shipped = context.getConfiguration().getAppender("Console").getLayout();
        appender = WriterAppender.newBuilder().setName("log-content").setTarget(logs).setLayout(shipped).build();
        appender.start();
        context.getConfiguration().addAppender(appender);
        context.getConfiguration().getRootLogger().addAppender(appender, null, null);
        context.updateLoggers();
    }

    @AfterEach
    void restore() {
        Common.storeFactory = originalStore;
        final LoggerContext context = (LoggerContext) LogManager.getContext(false);
        context.getConfiguration().getRootLogger().removeAppender("log-content");
        context.updateLoggers();
        appender.stop();
    }

    private void input(final String key, final byte[] data) {
        store.put(Fixtures.INPUT, key, data, "application/octet-stream");
    }

    private static int process(final String... args) {
        ai.philterd.batch.keys.Secrets.forget();
        return PhilterBatch.execute(args);
    }

    @Test
    void aRunsLogsHoldNoDocumentTextValueOrKey() throws Exception {
        final String text = "Dear Avery Quillfeather of 12 Larkspur Avenue, your SSN is 123-45-6789; write to "
                + "avery.quill@example.com.\n";
        // Redacted as plain text, and the value in a key, which can hold a person's name.
        input("in/Avery Quillfeather/letter.txt", text.getBytes(StandardCharsets.UTF_8));
        // Not UTF-8: quarantined UNDECODABLE.
        input("in/latin.txt", ("café " + text).getBytes(StandardCharsets.ISO_8859_1));
        // A CSV and an email, redacted by their Phileas services.
        input("in/people.csv", ("name,ssn,email,street\nAvery Quillfeather,123-45-6789,avery.quill@example.com,"
                + "12 Larkspur Avenue\n").getBytes(StandardCharsets.UTF_8));
        input("in/message.eml", ("From: avery.quill@example.com\r\nTo: records@example.org\r\nSubject: Quillfeather"
                + "\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n" + text).getBytes(StandardCharsets.UTF_8));
        // A PDF's signature over text that is no PDF: the PDF library fails on it, and its exception's message could
        // quote the bytes.
        input("in/broken.pdf", ("%PDF-1.7\n" + text + "%%EOF\n").getBytes(StandardCharsets.UTF_8));

        final Path policy = dir.resolve("policy.json");
        Files.writeString(policy, Fixtures.REGEX_POLICY);
        final Path config = dir.resolve("run.yaml");
        Files.writeString(config, """
                run_id: log-content
                input: {bucket: input-bucket, prefix: in/}
                output: {bucket: output-bucket, prefix: out/, mode: text}
                policy: %s
                input_types: {handled: [text, csv, email, pdf]}
                lease: {initial_seconds: 60, renew_seconds: 10}
                worker: {threads: 2, onnx_threads: 1}
                sample: {size: 2}
                release_gate: {enabled: false}
                quarantine: {max_percent: 100}
                """.formatted(policy));
        final String c = config.toString();

        assertEquals(ExitCodes.OK, process("inventory", "-c", c));
        assertEquals(ExitCodes.OK, process("sample", "-c", c));
        assertEquals(ExitCodes.OK, process("approve", "-c", c, "sample", "--by", "Example Reviewer"));
        assertEquals(ExitCodes.OK, process("work", "-c", c));
        assertEquals(ExitCodes.OK, process("finalize", "-c", c));

        final String logged = logs.toString();
        // The run did log, through every step, including quarantines and a library's failure.
        assertTrue(logged.contains("Finalized run log-content"), logged);
        assertTrue(logged.contains("UNDECODABLE"), logged);
        assertTrue(logged.contains("Wrote the sample report"), logged);
        final String lower = logged.toLowerCase(Locale.ROOT);
        for (final String value : VALUES) {
            assertFalse(lower.contains(value.toLowerCase(Locale.ROOT)), "A log line holds '" + value + "':\n" + logged);
        }
        for (final String key : List.of("letter.txt", "latin.txt", "people.csv", "message.eml", "broken.pdf")) {
            assertFalse(logged.contains(key), "A log line holds the input key '" + key + "':\n" + logged);
        }
    }

    @Test
    void phileasDoesNotLogAnIgnoredPattern() {
        // Phileas warns that an ignored pattern was slow on a token with the pattern, which can hold a literal value.
        final LoggerContext context = (LoggerContext) LogManager.getContext(false);
        assertEquals(org.apache.logging.log4j.Level.ERROR, context.getConfiguration()
                .getLoggerConfig(ai.philterd.phileas.policy.IgnoredPattern.class.getName()).getLevel());
        LogManager.getLogger(ai.philterd.phileas.policy.IgnoredPattern.class).warn("Ignored pattern took longer than "
                + "1000 ms on a 30 character token, so the token is not ignored. Pattern: Quillfeather");
        assertFalse(logs.toString().contains("Quillfeather"), logs.toString());
        // Phileas's other warnings are still logged.
        LogManager.getLogger(ai.philterd.phileas.policy.Policy.class).warn("A warning from Phileas.");
        assertTrue(logs.toString().contains("A warning from Phileas."), logs.toString());
    }

}
