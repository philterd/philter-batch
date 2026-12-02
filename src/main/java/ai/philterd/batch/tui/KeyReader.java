/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.tui;

import java.io.IOException;

/** Turns a terminal's input, read in raw mode, into keys: characters and the usual escape sequences. */
public final class KeyReader {

    /** A read that ran out of time, as JLine's {@code NonBlockingReader} returns it. */
    public static final int TIMED_OUT = -2;

    /** How long the rest of an escape sequence may take after its ESC; longer, and the ESC was the Escape key. */
    static final long SEQUENCE_MILLIS = 50;

    /** Reads one character within a time; {@link #TIMED_OUT} when none came, -1 at the end of input. */
    public interface Source {
        int read(long timeoutMillis) throws IOException;
    }

    private final Source in;
    /** A character read after an ESC that did not start a sequence, given back by the next read. */
    private int pending = TIMED_OUT;

    public KeyReader(final Source in) {
        this.in = in;
    }

    /** The next key, or {@link Key#NONE} when none was pressed within {@code timeoutMillis}. */
    public Key next(final long timeoutMillis) throws IOException {
        final int c;
        if (pending != TIMED_OUT) {
            c = pending;
            pending = TIMED_OUT;
        } else {
            c = in.read(Math.max(1, timeoutMillis));
        }
        if (c == TIMED_OUT) {
            return Key.NONE;
        }
        if (c < 0) {
            return Key.of(Key.Type.END_OF_INPUT);
        }
        return switch (c) {
            case 27 -> escape();
            case '\r', '\n' -> Key.of(Key.Type.ENTER);
            case 127, 8 -> Key.of(Key.Type.BACKSPACE);
            case 3 -> Key.of(Key.Type.INTERRUPT);
            default -> c < 32 ? Key.NONE : Key.of((char) c);
        };
    }

    private Key escape() throws IOException {
        final int c = in.read(SEQUENCE_MILLIS);
        if (c != '[' && c != 'O') {
            // The Escape key alone, or followed quickly by another key, which is kept.
            if (c != TIMED_OUT) {
                pending = c;
            }
            return Key.of(Key.Type.ESCAPE);
        }
        // The sequence's parameters (digits and ;), then its final character, read whole so none of it is left
        // over as typed text: ESC [ 5 ~ is Page Up, ESC [ 1 ; 5 A is Ctrl+Up, read as Up.
        final StringBuilder params = new StringBuilder();
        int next;
        while ((next = in.read(SEQUENCE_MILLIS)) >= 0x30 && next <= 0x3F) {
            params.append((char) next);
        }
        switch (next) {
            case 'A': return Key.of(Key.Type.UP);
            case 'B': return Key.of(Key.Type.DOWN);
            case 'C': return Key.of(Key.Type.RIGHT);
            case 'D': return Key.of(Key.Type.LEFT);
            case 'H': return Key.of(Key.Type.HOME);
            case 'F': return Key.of(Key.Type.END);
            default: break;
        }
        if (next != '~') {
            return Key.NONE;
        }
        final int semicolon = params.indexOf(";");
        return switch (semicolon < 0 ? params.toString() : params.substring(0, semicolon)) {
            case "1", "7" -> Key.of(Key.Type.HOME);
            case "4", "8" -> Key.of(Key.Type.END);
            case "5" -> Key.of(Key.Type.PAGE_UP);
            case "6" -> Key.of(Key.Type.PAGE_DOWN);
            default -> Key.NONE;
        };
    }

}
