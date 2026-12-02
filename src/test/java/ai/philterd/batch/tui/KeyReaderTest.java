/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.tui;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KeyReaderTest {

    /** Characters as a terminal sends them; after the last, reads time out. */
    private static KeyReader keys(final String input) {
        final Deque<Integer> chars = new ArrayDeque<>();
        input.chars().forEach(chars::add);
        return new KeyReader(timeout -> chars.isEmpty() ? KeyReader.TIMED_OUT : chars.removeFirst());
    }

    @Test
    void readsCharactersAndEscapeSequences() throws Exception {
        final KeyReader k = keys("a\r\u001b[A\u001bOB\u001b[5~\u001b[6~\u001b[H\u001b[4~\u007f\u0003\u001b");
        final List<Key> expected = List.of(Key.of('a'), Key.of(Key.Type.ENTER), Key.of(Key.Type.UP),
                Key.of(Key.Type.DOWN), Key.of(Key.Type.PAGE_UP), Key.of(Key.Type.PAGE_DOWN), Key.of(Key.Type.HOME),
                Key.of(Key.Type.END), Key.of(Key.Type.BACKSPACE), Key.of(Key.Type.INTERRUPT), Key.of(Key.Type.ESCAPE),
                Key.NONE);
        for (final Key e : expected) {
            assertEquals(e, k.next(10));
        }
    }

    @Test
    void aModifiedKeyLeavesNothingBehindAndAKeyAfterEscapeIsKept() throws Exception {
        // Ctrl+Up, Shift+Page Down, then Escape quickly followed by q.
        final KeyReader k = keys("\u001b[1;5A\u001b[6;2~\u001bq");
        assertEquals(Key.of(Key.Type.UP), k.next(10));
        assertEquals(Key.of(Key.Type.PAGE_DOWN), k.next(10));
        assertEquals(Key.of(Key.Type.ESCAPE), k.next(10));
        assertEquals(Key.of('q'), k.next(10));
        assertEquals(Key.NONE, k.next(10));
    }

    @Test
    void anUnknownSequenceIsIgnoredAndTheEndOfInputSaid() throws Exception {
        final KeyReader k = keys("\u001b[99x");
        assertEquals(Key.NONE, k.next(10));
        assertEquals(Key.of(Key.Type.END_OF_INPUT), new KeyReader(timeout -> -1).next(10));
    }

}
